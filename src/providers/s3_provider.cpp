#include "s3_provider.h"
#include "sigv4.h"
#include "sha256_hmac.h"
#include "http_util.h"
#include "json.h"
#include "xml_util.h"

#include <ctime>
#include <cstdio>
#include <algorithm>
#include <chrono>
#include <random>
#include <thread>

static std::string JsonStr(const Json::Value& root, const char* key) {
    const auto& v = root[key];
    return (v.type == Json::Type::String) ? v.str() : std::string();
}

static bool JsonBool(const Json::Value& root, const char* key, bool dflt) {
    const auto& v = root[key];
    if (v.type == Json::Type::Bool) return v.boolean();
    return dflt;
}

static uint64_t JsonU64(const Json::Value& root, const char* key, uint64_t dflt) {
    const auto& v = root[key];
    if (v.type == Json::Type::Number && v.numVal >= 0) return static_cast<uint64_t>(v.integer());
    if (v.type == Json::Type::String && !v.str().empty())
        return static_cast<uint64_t>(strtoull(v.str().c_str(), nullptr, 10));
    return dflt;
}

static bool ExtractXmlTag(const std::string& xml, const char* tag,
                          size_t& from, std::string& out) {
    std::string open = std::string("<") + tag + ">";
    std::string close = std::string("</") + tag + ">";
    size_t o = xml.find(open, from);
    if (o == std::string::npos) return false;
    size_t start = o + open.size();
    size_t c = xml.find(close, start);
    if (c == std::string::npos) return false;
    out = xml.substr(start, c - start);
    from = c + close.size();
    return true;
}

bool S3Provider::Init(const std::string& configPath) {
    auto store = CreateTokenStore();
    if (!store) return false;
    std::string json = store->Read(configPath);
    if (json.empty()) return false;

    Json::Value root = Json::Parse(json);
    if (root.type != Json::Type::Object) return false;

    m_accessKey = JsonStr(root, "access_key_id");
    m_secretKey = JsonStr(root, "secret_access_key");
    m_bucket    = JsonStr(root, "bucket");
    m_keyPrefix = JsonStr(root, "key_prefix");

    if (!ParseExtraCredentials(json)) return false;

    if (m_accessKey.empty() || m_secretKey.empty() || m_bucket.empty())
        return false;

    m_scheme = "https";
    std::string endpoint = JsonStr(root, "endpoint");
    if (!endpoint.empty()) {
        size_t s = endpoint.find("://");
        if (s != std::string::npos) {
            std::string scheme = endpoint.substr(0, s);
            if (scheme == "http" || scheme == "https") m_scheme = scheme;
            endpoint = endpoint.substr(s + 3);
        }
        size_t slash = endpoint.find('/');
        if (slash != std::string::npos) endpoint = endpoint.substr(0, slash);
        m_host = endpoint;
    } else {
        m_host = DefaultEndpoint();
    }
    if (m_host.empty()) return false;

    m_region = JsonStr(root, "region");
    if (m_region.empty()) m_region = DefaultRegion();

    m_signPayload = !ForceUnsignedPayload() && JsonBool(root, "sign_payload", false);

    {
        uint64_t thr = JsonU64(root, "multipart_threshold", 0);
        uint64_t ps  = JsonU64(root, "part_size", 0);
        if (thr > 0) m_multipartThreshold = static_cast<size_t>(thr);
        if (ps > 0)  m_partSize = static_cast<size_t>(ps);
        if (m_partSize < 5ull * 1024 * 1024) m_partSize = 5ull * 1024 * 1024;
    }

    m_sendChecksum = JsonBool(root, "checksum_integrity", true);

    if (!m_keyPrefix.empty()) {
        while (!m_keyPrefix.empty() && m_keyPrefix.front() == '/')
            m_keyPrefix.erase(m_keyPrefix.begin());
        if (!m_keyPrefix.empty() && m_keyPrefix.back() != '/')
            m_keyPrefix.push_back('/');
    }

    std::shared_ptr<IHttpTransport> transport(CreateHttpTransport(LogTag()).release());
    if (!transport || !transport->Init()) return false;

    TransportOptions opts;
    opts.allowInsecureHttp = (m_scheme == "http") ||
                             JsonBool(root, "allow_insecure_http", false);
    opts.allowInsecureTls = JsonBool(root, "allow_insecure_tls", false);
    opts.caCertPath = JsonStr(root, "ca_cert_path");
    transport->SetOptions(opts);

    {
        std::lock_guard<std::mutex> lk(m_transportMtx);
        m_transport = std::move(transport);
    }

    m_ready.store(true, std::memory_order_release);
    return true;
}

void S3Provider::Shutdown() {
    m_ready.store(false, std::memory_order_release);
    std::shared_ptr<IHttpTransport> transport;
    {
        std::lock_guard<std::mutex> lk(m_transportMtx);
        transport = std::move(m_transport);
    }
    if (transport) transport->Shutdown();
    std::fill(m_secretKey.begin(), m_secretKey.end(), '\0');
    m_secretKey.clear();
}

bool S3Provider::IsAuthenticated() const {
    return m_ready.load(std::memory_order_acquire);
}

std::string S3Provider::ToObjectKey(const std::string& relPath) const {
    return m_keyPrefix + relPath;
}

std::string S3Provider::CanonicalUri(const std::string& objectKey) const {
    std::string uri = "/" + HttpUtil::UrlEncode(m_bucket, /*preserveSlash=*/false);
    if (!objectKey.empty())
        uri += "/" + HttpUtil::UrlEncode(objectKey, /*preserveSlash=*/true);
    return uri;
}

HttpUtil::HttpResp S3Provider::SignedRequest(
        const char* method, const std::string& objectKey,
        const std::string& canonicalQuery, const std::string& body,
        const std::vector<std::pair<std::string, std::string>>& extraHeaders) {
    HttpUtil::HttpResp resp;
    std::shared_ptr<IHttpTransport> transport;
    {
        std::lock_guard<std::mutex> lk(m_transportMtx);
        transport = m_transport;
    }
    if (!m_ready.load(std::memory_order_acquire) || !transport) return resp;

    const std::string canonicalUri = CanonicalUri(objectKey);

    std::string payloadHash;
    if (m_signPayload)
        payloadHash = crypto::Sha256Hex(body);
    else
        payloadHash = "UNSIGNED-PAYLOAD";

    static constexpr int kMaxAttempts = 5;
    static thread_local std::mt19937 rng{std::random_device{}()};

    std::string url = m_scheme + "://" + m_host + canonicalUri;
    if (!canonicalQuery.empty()) url += "?" + canonicalQuery;

    for (int attempt = 0; attempt < kMaxAttempts; ++attempt) {
        if (attempt > 0) {
            int baseMs = 1000 * (1 << (attempt - 1));
            int jitter = std::uniform_int_distribution<int>(0, baseMs / 2)(rng);
            std::this_thread::sleep_for(std::chrono::milliseconds(baseMs + jitter));
        }

        std::string amzDate, dateStamp;
        sigv4::FormatSigV4Time((int64_t)time(nullptr), amzDate, dateStamp);

        sigv4::SignInput in;
        in.method = method;
        in.canonicalUri = canonicalUri;
        in.canonicalQuery = canonicalQuery;
        in.payloadHash = payloadHash;
        in.region = m_region;
        in.accessKey = m_accessKey;
        in.secretKey = m_secretKey;
        in.amzDate = amzDate;
        in.dateStamp = dateStamp;
        in.headers = {
            { "host", m_host },
            { "x-amz-content-sha256", payloadHash },
            { "x-amz-date", amzDate },
        };
        for (const auto& h : extraHeaders)
            in.headers.push_back({ h.first, h.second });

        sigv4::SignResult sig = sigv4::Sign(in);

        std::vector<std::string> headers = {
            "Host: " + m_host,
            std::string("x-amz-content-sha256: ") + payloadHash,
            "x-amz-date: " + amzDate,
            "Authorization: " + sig.authorization,
        };
        for (const auto& h : extraHeaders)
            headers.push_back(h.first + ": " + h.second);

        resp = transport->RequestUrl(method, url, body, headers);

        // TLS/cert failures fail identically every attempt; don't retry.
        if (resp.tlsFailure) return resp;

        bool shouldRetry = (resp.status == 429 || resp.status == 500 ||
                             resp.status == 502 || resp.status == 503 ||
                             resp.status == 0);
        if (!shouldRetry) return resp;

        if (resp.status == 429)
            g_rateLimitHits.fetch_add(1, std::memory_order_relaxed);
    }

    return resp;
}

std::vector<std::pair<std::string, std::string>>
S3Provider::ChecksumHeader(const uint8_t* data, size_t len) const {
    if (!m_sendChecksum) return {};
    return {{ "x-amz-checksum-sha256", crypto::Sha256Base64(data, len) }};
}

bool S3Provider::Upload(const std::string& path, const uint8_t* data, size_t len) {
    const std::string objectKey = ToObjectKey(path);

    if (len > m_multipartThreshold)
        return UploadMultipart(objectKey, data, len);

    std::string body(reinterpret_cast<const char*>(data), len);
    HttpUtil::HttpResp r = SignedRequest("PUT", objectKey, "", body,
                                         ChecksumHeader(data, len));
    return r.status == 200;
}

bool S3Provider::Download(const std::string& path, std::vector<uint8_t>& outData) {
    HttpUtil::HttpResp r = SignedRequest("GET", ToObjectKey(path), "", "");
    if (r.status != 200) return false;
    outData.assign(r.body.begin(), r.body.end());
    return true;
}

bool S3Provider::Remove(const std::string& path) {
    HttpUtil::HttpResp r = SignedRequest("DELETE", ToObjectKey(path), "", "");
    return r.status == 204 || r.status == 200 || r.status == 404;
}

ICloudProvider::ExistsStatus S3Provider::CheckExists(const std::string& path) {
    HttpUtil::HttpResp r = SignedRequest("HEAD", ToObjectKey(path), "", "");
    if (r.status == 200) return ExistsStatus::Exists;
    if (r.status == 404) return ExistsStatus::Missing;
    return ExistsStatus::Error;
}

bool S3Provider::ListPage(const std::string& prefix, const std::string& continuationToken,
                          std::vector<FileInfo>& outFiles, bool& outTruncated,
                          std::string& outNextToken) {
    outTruncated = false;
    outNextToken.clear();

    std::string query;
    auto append = [&](const std::string& k, const std::string& v) {
        if (!query.empty()) query += "&";
        query += HttpUtil::UrlEncode(k, false) + "=" + HttpUtil::UrlEncode(v, false);
    };
    if (!continuationToken.empty())
        append("continuation-token", continuationToken);
    append("list-type", "2");
    if (!prefix.empty())
        append("prefix", ToObjectKey(prefix));

    HttpUtil::HttpResp r = SignedRequest("GET", "", query, "");
    if (r.status != 200) return false;

    const std::string& xml = r.body;

    {
        size_t p = 0;
        std::string trunc;
        if (ExtractXmlTag(xml, "IsTruncated", p, trunc))
            outTruncated = (trunc == "true");
        size_t p2 = 0;
        std::string next;
        if (ExtractXmlTag(xml, "NextContinuationToken", p2, next))
            outNextToken = XmlUtil::Unescape(next);
    }

    size_t pos = 0;
    for (;;) {
        std::string contents;
        if (!ExtractXmlTag(xml, "Contents", pos, contents)) break;

        size_t cp = 0;
        std::string key, size, lastMod;
        ExtractXmlTag(contents, "Key", cp, key);
        cp = 0; ExtractXmlTag(contents, "Size", cp, size);
        cp = 0; ExtractXmlTag(contents, "LastModified", cp, lastMod);
        if (key.empty()) continue;

        std::string relKey = XmlUtil::Unescape(key);
        if (!m_keyPrefix.empty() && relKey.compare(0, m_keyPrefix.size(), m_keyPrefix) == 0)
            relKey = relKey.substr(m_keyPrefix.size());

        FileInfo fi;
        fi.path = relKey;
        fi.size = size.empty() ? 0 : (uint64_t)strtoull(size.c_str(), nullptr, 10);
        fi.modifiedTime = lastMod.empty() ? 0 : (uint64_t)HttpUtil::Iso8601ToUnix(lastMod);
        outFiles.push_back(std::move(fi));
    }
    return true;
}

bool S3Provider::ListChecked(const std::string& prefix, std::vector<FileInfo>& outFiles,
                             bool* outComplete) {
    if (outComplete) *outComplete = false;
    outFiles.clear();

    std::string token;
    for (;;) {
        bool truncated = false;
        std::string next;
        if (!ListPage(prefix, token, outFiles, truncated, next))
            return false;
        if (!truncated) break;
        if (next.empty()) return false;
        token = next;
    }

    if (outComplete) *outComplete = true;
    return true;
}

std::vector<ICloudProvider::FileInfo> S3Provider::List(const std::string& prefix) {
    std::vector<FileInfo> files;
    ListChecked(prefix, files, nullptr);
    return files;
}

std::string S3Provider::MultipartCreate(const std::string& objectKey) {
    HttpUtil::HttpResp r = SignedRequest("POST", objectKey, "uploads=", "");
    if (r.status != 200) return {};
    size_t p = 0;
    std::string uploadId;
    if (!ExtractXmlTag(r.body, "UploadId", p, uploadId)) return {};
    return XmlUtil::Unescape(uploadId);
}

std::string S3Provider::MultipartUploadPart(const std::string& objectKey,
                                            const std::string& uploadId, int partNumber,
                                            const uint8_t* data, size_t len) {
    std::string query = "partNumber=" + std::to_string(partNumber) +
                        "&uploadId=" + HttpUtil::UrlEncode(uploadId, false);
    std::string body(reinterpret_cast<const char*>(data), len);
    HttpUtil::HttpResp r = SignedRequest("PUT", objectKey, query, body,
                                         ChecksumHeader(data, len));
    if (r.status != 200) return {};
    auto it = r.headers.find("etag");
    return (it != r.headers.end()) ? it->second : std::string();
}

bool S3Provider::MultipartComplete(const std::string& objectKey, const std::string& uploadId,
                                   const std::vector<std::string>& etags) {
    std::string body = "<CompleteMultipartUpload>";
    for (size_t i = 0; i < etags.size(); ++i) {
        body += "<Part><PartNumber>" + std::to_string((int)i + 1) +
                "</PartNumber><ETag>" + XmlUtil::Escape(etags[i]) + "</ETag></Part>";
    }
    body += "</CompleteMultipartUpload>";

    std::string query = "uploadId=" + HttpUtil::UrlEncode(uploadId, false);
    HttpUtil::HttpResp r = SignedRequest("POST", objectKey, query, body);
    if (r.status != 200) return false;
    if (r.body.find("<Error>") != std::string::npos) return false;
    return true;
}

void S3Provider::MultipartAbort(const std::string& objectKey, const std::string& uploadId) {
    if (uploadId.empty()) return;
    std::string query = "uploadId=" + HttpUtil::UrlEncode(uploadId, false);
    SignedRequest("DELETE", objectKey, query, "");
}

bool S3Provider::UploadMultipart(const std::string& objectKey, const uint8_t* data, size_t len) {
    std::string uploadId = MultipartCreate(objectKey);
    if (uploadId.empty()) return false;

    std::vector<std::string> etags;
    etags.reserve(len / m_partSize + 1);

    int partNumber = 1;
    for (size_t off = 0; off < len; off += m_partSize, ++partNumber) {
        size_t chunk = std::min(m_partSize, len - off);
        std::string etag = MultipartUploadPart(objectKey, uploadId, partNumber,
                                               data + off, chunk);
        if (etag.empty()) {
            MultipartAbort(objectKey, uploadId);
            return false;
        }
        etags.push_back(std::move(etag));
    }

    if (!MultipartComplete(objectKey, uploadId, etags)) {
        MultipartAbort(objectKey, uploadId);
        return false;
    }
    return true;
}
