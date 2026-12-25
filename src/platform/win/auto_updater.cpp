#include "auto_updater.h"
#include "cr_api.h"
#include "file_util.h"
#include "http_util.h"
#include "json.h"
#include "log.h"
#include "sha256_hmac.h"

#include <windows.h>
#include <winhttp.h>
#include <wincrypt.h>

#include <cctype>
#include <cstdio>
#include <string>

namespace CloudIntercept {

namespace {

bool ParseVersion(const std::string& s, int out[3]) {
    // "2.0.3" or "v2.0.3" -> {2, 0, 3}
    const char* p = s.c_str();
    if (*p == 'v' || *p == 'V') ++p;
    return sscanf(p, "%d.%d.%d", &out[0], &out[1], &out[2]) == 3;
}

bool IsNewerVersion(const int remote[3], const int local[3]) {
    for (int i = 0; i < 3; i++) {
        if (remote[i] > local[i]) return true;
        if (remote[i] < local[i]) return false;
    }
    return false;
}

bool IsPrereleaseTag(const std::string& tag) {
    static const char* suffixes[] = { "-test", "-pre", "-rc", "-beta", "-alpha" };
    for (auto suf : suffixes) {
        if (tag.find(suf) != std::string::npos)
            return true;
    }
    return false;
}

std::string GetDllPath() {
    wchar_t wpath[MAX_PATH];
    HMODULE hMod = nullptr;
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                       GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                       reinterpret_cast<LPCWSTR>(&GetDllPath), &hMod);
    DWORD n = GetModuleFileNameW(hMod, wpath, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) return {};
    return FileUtil::WideToUtf8(wpath, n);
}

// SHA-256 of a file on disk, lowercase hex.
std::string ComputeFileSHA256(const std::string& path) {
    HANDLE hFile = CreateFileW(FileUtil::Utf8ToPath(path).c_str(),
        GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) return {};

    HCRYPTPROV hProv = 0;
    HCRYPTHASH hHash = 0;
    std::string result;

    if (CryptAcquireContextW(&hProv, nullptr, nullptr, PROV_RSA_AES, CRYPT_VERIFYCONTEXT)) {
        if (CryptCreateHash(hProv, CALG_SHA_256, 0, 0, &hHash)) {
            BYTE buf[8192];
            DWORD bytesRead = 0;
            bool ok = true;
            while (ReadFile(hFile, buf, sizeof(buf), &bytesRead, nullptr) && bytesRead > 0) {
                if (!CryptHashData(hHash, buf, bytesRead, 0)) { ok = false; break; }
            }
            if (ok) {
                BYTE hash[32];
                DWORD hashLen = 32;
                if (CryptGetHashParam(hHash, HP_HASHVAL, hash, &hashLen, 0)) {
                    static const char hex[] = "0123456789abcdef";
                    result.reserve(64);
                    for (DWORD i = 0; i < hashLen; i++) {
                        result += hex[hash[i] >> 4];
                        result += hex[hash[i] & 0xF];
                    }
                }
            }
            CryptDestroyHash(hHash);
        }
        CryptReleaseContext(hProv, 0);
    }
    CloseHandle(hFile);
    return result;
}

} // namespace

void TryAutoUpdateDll(const AutoUpdateNotifyFn& notifyFn) {
    LOG("[AutoUpdate] Checking for DLL update (local version: %s)...", CR_RELEASE_VERSION);

    // Fetch releases from GitHub
    HINTERNET hSession = WinHttpOpen(L"CloudRedirect-AutoUpdate/1.0",
        WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
        WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, 0);
    if (!hSession) {
        LOG("[AutoUpdate] WinHttpOpen failed: %u", GetLastError());
        return;
    }
    WinHttpSetTimeouts(hSession, 5000, 5000, 10000, 10000);

    HINTERNET hConn = WinHttpConnect(hSession, L"api.github.com",
        INTERNET_DEFAULT_HTTPS_PORT, 0);
    if (!hConn) {
        LOG("[AutoUpdate] WinHttpConnect failed: %u", GetLastError());
        WinHttpCloseHandle(hSession);
        return;
    }

    HINTERNET hReq = WinHttpOpenRequest(hConn, L"GET",
        L"/repos/Vigno04/CloudRedirect/releases",
        nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES,
        WINHTTP_FLAG_SECURE);
    if (!hReq) {
        LOG("[AutoUpdate] WinHttpOpenRequest failed: %u", GetLastError());
        WinHttpCloseHandle(hConn);
        WinHttpCloseHandle(hSession);
        return;
    }

    WinHttpAddRequestHeaders(hReq, L"Accept: application/vnd.github+json", (DWORD)-1,
        WINHTTP_ADDREQ_FLAG_ADD);

    BOOL ok = WinHttpSendRequest(hReq, WINHTTP_NO_ADDITIONAL_HEADERS, 0, nullptr, 0, 0, 0);
    if (ok) ok = WinHttpReceiveResponse(hReq, nullptr);
    if (!ok) {
        LOG("[AutoUpdate] GitHub API request failed: %u", GetLastError());
        WinHttpCloseHandle(hReq);
        WinHttpCloseHandle(hConn);
        WinHttpCloseHandle(hSession);
        return;
    }

    DWORD statusCode = 0, codeLen = sizeof(statusCode);
    WinHttpQueryHeaders(hReq, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
        WINHTTP_HEADER_NAME_BY_INDEX, &statusCode, &codeLen, WINHTTP_NO_HEADER_INDEX);

    if (statusCode != 200) {
        LOG("[AutoUpdate] GitHub API returned HTTP %u", statusCode);
        WinHttpCloseHandle(hReq);
        WinHttpCloseHandle(hConn);
        WinHttpCloseHandle(hSession);
        return;
    }

    std::string body;
    DWORD avail = 0, got = 0;
    while (WinHttpQueryDataAvailable(hReq, &avail) && avail > 0) {
        if (body.size() + avail > 2 * 1024 * 1024) break; // 2MB cap
        size_t off = body.size();
        body.resize(off + avail);
        got = 0;
        WinHttpReadData(hReq, &body[off], avail, &got);
        body.resize(off + got);
    }
    WinHttpCloseHandle(hReq);
    WinHttpCloseHandle(hConn);

    // Parse releases
    auto releases = Json::Parse(body);
    if (releases.type != Json::Type::Array || releases.size() == 0) {
        LOG("[AutoUpdate] No releases found or parse error");
        WinHttpCloseHandle(hSession);
        return;
    }

    // Find first non-prerelease, non-draft release with DLL asset
    std::string bestTag;
    std::string dllDownloadUrl;
    std::string sha256DownloadUrl;

    for (size_t i = 0; i < releases.size(); i++) {
        auto& rel = releases[i];
        if (rel["prerelease"].type == Json::Type::Bool && rel["prerelease"].boolean())
            continue;
        if (rel["draft"].type == Json::Type::Bool && rel["draft"].boolean())
            continue;
        std::string tag = rel["tag_name"].str();
        if (tag.empty()) continue;
        if (IsPrereleaseTag(tag)) continue;

        int ver[3] = {};
        if (!ParseVersion(tag, ver)) continue;

        auto& assets = rel["assets"];
        if (assets.type != Json::Type::Array) continue;

        std::string dllUrl, hashUrl;
        for (size_t j = 0; j < assets.size(); j++) {
            std::string name = assets[j]["name"].str();
            if (name == "cloud_redirect.dll")
                dllUrl = assets[j]["browser_download_url"].str();
            else if (name == "cloud_redirect.dll.sha256")
                hashUrl = assets[j]["browser_download_url"].str();
        }
        if (dllUrl.empty()) continue;

        bestTag = tag;
        dllDownloadUrl = dllUrl;
        sha256DownloadUrl = hashUrl;
        break;
    }

    if (bestTag.empty()) {
        LOG("[AutoUpdate] No suitable release found with cloud_redirect.dll asset");
        WinHttpCloseHandle(hSession);
        return;
    }

    LOG("[AutoUpdate] Latest release: %s", bestTag.c_str());

    // Only update to a newer version.
    int localVer[3] = {}, remoteVer[3] = {};
    if (ParseVersion(CR_RELEASE_VERSION, localVer) && ParseVersion(bestTag, remoteVer)) {
        if (!IsNewerVersion(remoteVer, localVer)) {
            LOG("[AutoUpdate] DLL is up to date (version match: %s)", CR_RELEASE_VERSION);
            WinHttpCloseHandle(hSession);
            return;
        }
    }

    auto isAllowedGitHubUrl = [](const std::string& url, std::string& outHost, std::string& outPath) -> bool {
        if (url.rfind("https://", 0) != 0) return false;
        size_t hostStart = 8;
        size_t pathStart = url.find('/', hostStart);
        outHost = (pathStart != std::string::npos) ? url.substr(hostStart, pathStart - hostStart) : url.substr(hostStart);
        outPath = (pathStart != std::string::npos) ? url.substr(pathStart) : "/";
        std::string lowerHost = outHost;
        for (char& c : lowerHost) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
        return lowerHost == "github.com" ||
               lowerHost == "objects.githubusercontent.com" ||
               lowerHost == "release-assets.githubusercontent.com";
    };

    // Require published SHA-256 manifest so downloaded DLL integrity is always verified (fail closed).
    std::string dllPath = GetDllPath();
    std::string expectedRemoteHash;
    if (sha256DownloadUrl.empty()) {
        LOG("[AutoUpdate] Release missing .sha256 asset, refusing unverified update");
        WinHttpCloseHandle(hSession);
        return;
    }
    {
        auto fetchSmallFile = [&](const std::string& fullUrl) -> std::string {
            std::string host, path;
            if (!isAllowedGitHubUrl(fullUrl, host, path)) return {};

            auto wHost = HttpUtil::Widen(host);
            auto wPath = HttpUtil::Widen(path);
            HINTERNET hC = WinHttpConnect(hSession, wHost.c_str(), INTERNET_DEFAULT_HTTPS_PORT, 0);
            if (!hC) return {};
            HINTERNET hR = WinHttpOpenRequest(hC, L"GET", wPath.c_str(),
                nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, WINHTTP_FLAG_SECURE);
            if (!hR) { WinHttpCloseHandle(hC); return {}; }
            DWORD pol = WINHTTP_OPTION_REDIRECT_POLICY_DISALLOW_HTTPS_TO_HTTP;
            WinHttpSetOption(hR, WINHTTP_OPTION_REDIRECT_POLICY, &pol, sizeof(pol));

            BOOL s = WinHttpSendRequest(hR, WINHTTP_NO_ADDITIONAL_HEADERS, 0, nullptr, 0, 0, 0);
            if (s) s = WinHttpReceiveResponse(hR, nullptr);
            std::string result;
            if (s) {
                DWORD code = 0, cl = sizeof(code);
                WinHttpQueryHeaders(hR, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                    WINHTTP_HEADER_NAME_BY_INDEX, &code, &cl, WINHTTP_NO_HEADER_INDEX);
                if (code == 200) {
                    DWORD a = 0, g = 0;
                    while (WinHttpQueryDataAvailable(hR, &a) && a > 0) {
                        if (result.size() + a > 4096) { result.clear(); break; }
                        size_t o = result.size();
                        result.resize(o + a);
                        g = 0;
                        if (!WinHttpReadData(hR, &result[o], a, &g)) { result.clear(); break; }
                        result.resize(o + g);
                    }
                }
            }
            WinHttpCloseHandle(hR);
            WinHttpCloseHandle(hC);
            return result;
        };

        std::string rawHash = fetchSmallFile(sha256DownloadUrl);
        size_t start = rawHash.find_first_not_of(" \t\r\n");
        if (start != std::string::npos) rawHash = rawHash.substr(start);
        size_t end = rawHash.find_first_of(" \t\r\n");
        if (end != std::string::npos) rawHash = rawHash.substr(0, end);
        bool validHex = (rawHash.size() == 64);
        for (char& c : rawHash) {
            c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) validHex = false;
        }
        if (!validHex) {
            LOG("[AutoUpdate] Could not fetch valid 64-hex remote SHA-256 (%zu bytes), aborting update",
                rawHash.size());
            WinHttpCloseHandle(hSession);
            return;
        }
        expectedRemoteHash = rawHash;
        LOG("[AutoUpdate] Remote DLL SHA-256: %s", expectedRemoteHash.c_str());

        if (!dllPath.empty()) {
            std::string localHash = ComputeFileSHA256(dllPath);
            for (char& c : localHash) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
            if (!localHash.empty()) {
                LOG("[AutoUpdate] Local DLL SHA-256: %s", localHash.c_str());
                if (localHash == expectedRemoteHash) {
                    LOG("[AutoUpdate] DLL is up to date (hash match)");
                    WinHttpCloseHandle(hSession);
                    return;
                }
                LOG("[AutoUpdate] Hash mismatch, update needed");
            }
        }
    }

    // Download the DLL (HTTPS only, disallow HTTPS -> HTTP downgrade redirects).
    auto downloadDll = [&](const std::string& fullUrl) -> std::string {
        std::string host, path;
        if (!isAllowedGitHubUrl(fullUrl, host, path)) return {};

        auto wHost = HttpUtil::Widen(host);
        auto wPath = HttpUtil::Widen(path);

        HINTERNET hDlConn = WinHttpConnect(hSession, wHost.c_str(),
            INTERNET_DEFAULT_HTTPS_PORT, 0);
        if (!hDlConn) return {};

        HINTERNET hDlReq = WinHttpOpenRequest(hDlConn, L"GET", wPath.c_str(),
            nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES,
            WINHTTP_FLAG_SECURE);
        if (!hDlReq) { WinHttpCloseHandle(hDlConn); return {}; }

        DWORD policy = WINHTTP_OPTION_REDIRECT_POLICY_DISALLOW_HTTPS_TO_HTTP;
        WinHttpSetOption(hDlReq, WINHTTP_OPTION_REDIRECT_POLICY, &policy, sizeof(policy));
        WinHttpSetTimeouts(hDlReq, 5000, 5000, 60000, 60000);

        ok = WinHttpSendRequest(hDlReq, WINHTTP_NO_ADDITIONAL_HEADERS, 0, nullptr, 0, 0, 0);
        if (ok) ok = WinHttpReceiveResponse(hDlReq, nullptr);

        std::string dlBody;
        if (ok) {
            DWORD dlStatus = 0, dlCodeLen = sizeof(dlStatus);
            WinHttpQueryHeaders(hDlReq, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                WINHTTP_HEADER_NAME_BY_INDEX, &dlStatus, &dlCodeLen, WINHTTP_NO_HEADER_INDEX);
            DWORD expectedLen = 0, expectedLenSize = sizeof(expectedLen);
            bool hasContentLength = WinHttpQueryHeaders(
                hDlReq, WINHTTP_QUERY_CONTENT_LENGTH | WINHTTP_QUERY_FLAG_NUMBER,
                WINHTTP_HEADER_NAME_BY_INDEX, &expectedLen, &expectedLenSize, WINHTTP_NO_HEADER_INDEX) != FALSE;
            if (dlStatus == 200) {
                DWORD a2 = 0, g2 = 0;
                bool readOk = true;
                while (WinHttpQueryDataAvailable(hDlReq, &a2) && a2 > 0) {
                    if (dlBody.size() + a2 > 10 * 1024 * 1024) { readOk = false; break; } // 10MB cap
                    size_t o2 = dlBody.size();
                    dlBody.resize(o2 + a2);
                    g2 = 0;
                    if (!WinHttpReadData(hDlReq, &dlBody[o2], a2, &g2)) {
                        readOk = false;
                        break;
                    }
                    dlBody.resize(o2 + g2);
                }
                if (!readOk || (hasContentLength && dlBody.size() != expectedLen)) {
                    LOG("[AutoUpdate] Truncated or failed DLL download (got %zu bytes, expected %u)",
                        dlBody.size(), hasContentLength ? expectedLen : 0u);
                    dlBody.clear();
                }
            } else {
                LOG("[AutoUpdate] Download returned HTTP %u", dlStatus);
            }
        }

        WinHttpCloseHandle(hDlReq);
        WinHttpCloseHandle(hDlConn);
        return dlBody;
    };

    std::string dllBytes = downloadDll(dllDownloadUrl);
    if (dllBytes.size() < 1024) {
        LOG("[AutoUpdate] Downloaded DLL too small (%zu bytes), aborting", dllBytes.size());
        WinHttpCloseHandle(hSession);
        return;
    }

    if (dllBytes[0] != 'M' || dllBytes[1] != 'Z') {
        LOG("[AutoUpdate] Downloaded file is not a valid PE, aborting");
        WinHttpCloseHandle(hSession);
        return;
    }

    std::string actualHash = crypto::Sha256Hex(dllBytes);
    if (actualHash != expectedRemoteHash) {
        LOG("[AutoUpdate] SHA-256 verification FAILED (expected %s, got %s) -- aborting update!",
            expectedRemoteHash.c_str(), actualHash.c_str());
        WinHttpCloseHandle(hSession);
        return;
    }
    LOG("[AutoUpdate] Downloaded %zu bytes (SHA-256 verified)", dllBytes.size());
    WinHttpCloseHandle(hSession);

    // Replace DLL on disk
    if (dllPath.empty()) {
        dllPath = GetDllPath();
        if (dllPath.empty()) {
            LOG("[AutoUpdate] Cannot determine DLL path, aborting");
            return;
        }
    }

    std::string newPath = dllPath + ".new";
    std::string oldPath = dllPath + ".old";

    if (!FileUtil::AtomicWriteBinary(newPath, dllBytes.data(), dllBytes.size())) {
        LOG("[AutoUpdate] Failed to write %s", newPath.c_str());
        return;
    }

    // Swap: current -> .old, .new -> current
    auto wDllPath = FileUtil::Utf8ToPath(dllPath);
    auto wNewPath = FileUtil::Utf8ToPath(newPath);
    auto wOldPath = FileUtil::Utf8ToPath(oldPath);

    DeleteFileW(wOldPath.c_str());

    if (!MoveFileW(wDllPath.c_str(), wOldPath.c_str())) {
        LOG("[AutoUpdate] Failed to rename DLL to .old: %u", GetLastError());
        DeleteFileW(wNewPath.c_str());
        return;
    }

    if (!MoveFileW(wNewPath.c_str(), wDllPath.c_str())) {
        LOG("[AutoUpdate] Failed to rename .new to DLL: %u, rolling back", GetLastError());
        MoveFileW(wOldPath.c_str(), wDllPath.c_str()); // rollback
        return;
    }

    LOG("[AutoUpdate] DLL updated: %s -> %s (takes effect on next Steam launch)",
        CR_RELEASE_VERSION, bestTag.c_str());

    std::string msg = "CloudRedirect DLL updated to " + bestTag +
        ".\n\nRestart Steam to use the new version.";
    if (notifyFn) {
        notifyFn(CR_NOTIFY_INFO, "CloudRedirect -- DLL Updated", msg.c_str());
    }
}

} // namespace CloudIntercept
