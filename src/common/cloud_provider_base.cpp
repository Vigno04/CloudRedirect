// Shared OAuth2 provider logic.

#include "cloud_provider_base.h"
#include "telemetry.h"
#include "json.h"
#include "log.h"

#include <algorithm>
#include <charconv>
#include <ctime>
#include <thread>
#include <chrono>
#include <atomic>
#include <random>

using HttpUtil::HttpResp;

// HTTP 429/403 hit counter for batch throughput telemetry.
std::atomic<uint64_t> g_rateLimitHits{0};

// In-flight upload byte cap (see header). Default 24 MB; overridden from
// config.json "upload_inflight_mb" at DLL init.
std::atomic<uint64_t> g_uploadInFlightCapBytes{24ull << 20};

// ── ParsePath ──────────────────────────────────────────────────────────────

bool CloudProviderBase::ParsePath(const std::string& path,
                                   uint32_t& accountId, uint32_t& appId,
                                   std::string& relFilename) {
    size_t s1 = path.find('/');
    size_t accountEnd = (s1 != std::string::npos) ? s1 : path.size();
    auto r1 = std::from_chars(path.data(), path.data() + accountEnd, accountId);
    if (r1.ec != std::errc{}) return false;
    if (r1.ptr != path.data() + accountEnd) return false;

    if (s1 == std::string::npos || s1 + 1 >= path.size()) {
        appId = kNoAppId;
        relFilename.clear();
        return true;
    }

    size_t s2 = path.find('/', s1 + 1);
    size_t appEnd = (s2 != std::string::npos) ? s2 : path.size();
    auto r2 = std::from_chars(path.data() + s1 + 1, path.data() + appEnd, appId);
    if (r2.ec != std::errc{}) return false;
    if (r2.ptr != path.data() + appEnd) return false;
    if (appId == kNoAppId) return false;  // reserved sentinel must not collide

    relFilename = (s2 != std::string::npos && s2 + 1 < path.size())
                  ? path.substr(s2 + 1) : std::string();
    return true;
}

// ── ThrottleApiCall ────────────────────────────────────────────────────────

static int64_t SteadyNowMs() {
    return (int64_t)std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

void CloudProviderBase::WaitForCooldown() {
    for (;;) {
        int64_t until = m_cooldownUntilMs.load(std::memory_order_acquire);
        int64_t now = SteadyNowMs();
        if (until <= now) return;
        // Sleep in slices so a longer cooldown set meanwhile is honored.
        std::this_thread::sleep_for(std::chrono::milliseconds(until - now < 500 ? until - now : 500));
    }
}

void CloudProviderBase::NoteRateLimit(const HttpResp& resp, int attempt) {
    static thread_local std::mt19937 rng{std::random_device{}()};
    int64_t delayMs = 1000LL << (attempt < 5 ? attempt : 5);   // 1s,2s,4s,8s,16s,32s
    auto it = resp.headers.find("retry-after");
    if (it != resp.headers.end()) {
        long secs = strtol(it->second.c_str(), nullptr, 10);
        if (secs > 0 && (int64_t)secs * 1000 > delayMs) delayMs = (int64_t)secs * 1000;
    }
    if (delayMs > 60000) delayMs = 60000;
    delayMs += std::uniform_int_distribution<int64_t>(0, delayMs / 4)(rng);
    int64_t target = SteadyNowMs() + delayMs;
    int64_t cur = m_cooldownUntilMs.load();
    while (cur < target &&
           !m_cooldownUntilMs.compare_exchange_weak(cur, target)) {}
}

void CloudProviderBase::ThrottleApiCall() {
    WaitForCooldown();
    using namespace std::chrono;
    uint64_t desired, last;
    do {
        last = m_lastApiCallTick.load(std::memory_order_acquire);
        uint64_t now = (uint64_t)duration_cast<milliseconds>(
            steady_clock::now().time_since_epoch()).count();
        // 60ms min spacing (~16 req/s); headroom over Google's ~10 req/s soft limit.
        desired = (last != 0 && now < last + 60) ? last + 60 : now;
    } while (!m_lastApiCallTick.compare_exchange_weak(last, desired,
                std::memory_order_acq_rel, std::memory_order_acquire));
    uint64_t now = (uint64_t)duration_cast<milliseconds>(
        steady_clock::now().time_since_epoch()).count();
    if (now < desired)
        std::this_thread::sleep_for(milliseconds(desired - now));
}

// ── Token lifecycle ────────────────────────────────────────────────────────

bool CloudProviderBase::LoadTokens() {
    if (!m_tokenStore) {
        LOG("%s LoadTokens: no token store configured", LogTag());
        return false;
    }
    auto content = m_tokenStore->Read(m_tokenPath);
    if (content.empty()) {
        // Token store already logged the specific error
        return false;
    }
    auto j = Json::Parse(content);
    m_tok.access = j["access_token"].str();
    m_tok.refresh = j["refresh_token"].str();
    m_tok.expiresAt = j["expires_at"].integer();
    m_tok.clientId = j["client_id"].str();
    m_tok.clientSecret = j["client_secret"].str();
    if (m_tok.refresh.empty()) {
        LOG("%s LoadTokens: token file exists but refresh_token is empty/missing", LogTag());
        return false;
    }
    return true;
}

bool CloudProviderBase::SaveTokens() {
    if (!m_tokenStore) return false;
    auto obj = Json::Object();
    obj.objVal["access_token"] = Json::String(m_tok.access);
    obj.objVal["refresh_token"] = Json::String(m_tok.refresh);
    obj.objVal["expires_at"] = Json::Number((double)m_tok.expiresAt);
    if (!m_tok.clientId.empty()) obj.objVal["client_id"] = Json::String(m_tok.clientId);
    if (!m_tok.clientSecret.empty()) obj.objVal["client_secret"] = Json::String(m_tok.clientSecret);

    std::string json = Json::Stringify(obj);
    if (!m_tokenStore->Write(m_tokenPath, json)) {
        LOG("%s WARNING: SaveTokens failed (write error)", LogTag());
        return false;
    }
    return true;
}

bool CloudProviderBase::TokenValid() const {
    return !m_tok.access.empty() && (int64_t)time(nullptr) < m_tok.expiresAt - 60;
}

std::string CloudProviderBase::LastAuthError() const {
    std::lock_guard<std::mutex> lock(m_mtx);
    return m_lastAuthError;
}

void CloudProviderBase::RecordAuthFailure(const std::string& reason) {
    AuthFailureCallback cb;
    {
        std::lock_guard<std::mutex> lock(m_mtx);
        m_authFailed.store(true, std::memory_order_release);
        if (!reason.empty()) m_lastAuthError = reason;
        cb = m_authFailureCb;
    }
    if (cb) cb(AuthFailureName());
}

bool CloudProviderBase::RefreshAccessToken() {
    std::string refreshTok;
    {
        std::lock_guard<std::mutex> lock(m_mtx);
        refreshTok = m_tok.refresh;
    }

    std::string body = BuildRefreshBody(refreshTok);
    auto r = Request("POST", TokenEndpointHost(), TokenEndpointPath(), body,
                     {"Content-Type: application/x-www-form-urlencoded"});
    if (r.status != 200) {
        // Network errors / 5xx / 429 are transient: retry soon and do NOT report
        // an auth failure (that would lock out every thread and show a dialog).
        const bool transient = (r.status == 0 || r.status == 429 || r.status >= 500);
        std::string oauthErr;
        if (!transient && !r.body.empty()) {
            auto ej = Json::Parse(r.body);
            std::string code = ej["error"].str();
            std::string desc = ej["error_description"].str();
            if (!code.empty() && !desc.empty()) oauthErr = code + ": " + desc;
            else if (!code.empty()) oauthErr = code;
            else if (!desc.empty()) oauthErr = desc;
        }
        if (oauthErr.empty() && !transient) {
            oauthErr = "HTTP " + std::to_string(r.status) + " during token refresh";
        }
        LOG("%s Token refresh failed: HTTP %d%s%s", LogTag(), r.status,
            transient ? " (transient, will retry)" : "",
            oauthErr.empty() ? "" : (" - " + oauthErr).c_str());
        {
            std::lock_guard<std::mutex> lock(m_mtx);
            // Transient: back off only ~3s instead of the full REFRESH_BACKOFF_SECS.
            m_lastRefreshFailTime = (int64_t)time(nullptr) -
                (transient ? (REFRESH_BACKOFF_SECS - 3) : 0);
        }
        if (!transient) RecordAuthFailure(oauthErr);
        return false;
    }
    auto j = Json::Parse(r.body);
    std::string newAccess = j["access_token"].str();
    if (newAccess.empty()) {
        LOG("%s Token refresh response missing access_token", LogTag());
        {
            std::lock_guard<std::mutex> lock(m_mtx);
            m_lastRefreshFailTime = (int64_t)time(nullptr);
        }
        RecordAuthFailure("Token refresh response missing access_token");
        return false;
    }
    int64_t expiresIn = j["expires_in"].integer();
    if (expiresIn <= 0) expiresIn = 3600;
    auto newRefresh = j["refresh_token"].str();

    std::lock_guard<std::mutex> lock(m_mtx);
    m_tok.access = std::move(newAccess);
    m_tok.expiresAt = (int64_t)time(nullptr) + expiresIn;
    if (!newRefresh.empty()) m_tok.refresh = std::move(newRefresh);
    m_authFailed.store(false, std::memory_order_release);
    m_lastAuthError.clear();
    if (!SaveTokens()) {
        LOG("%s WARNING: rotated refresh token may be lost if process crashes!", LogTag());
    }
    m_lastRefreshFailTime = 0;
    LOG("%s Token refreshed, valid for %lld s", LogTag(), (long long)expiresIn);
    return true;
}

std::string CloudProviderBase::ForceRefreshAccessToken() {
    {
        std::lock_guard<std::mutex> lock(m_mtx);
        m_tok.access.clear();
        m_tok.expiresAt = 0;
        m_lastRefreshFailTime = 0;
    }
    return GetAccessToken();
}

std::string CloudProviderBase::GetAccessToken() {
    std::unique_lock<std::mutex> lock(m_mtx);

    if (TokenValid()) return m_tok.access;
    if (m_tok.refresh.empty()) {
        lock.unlock();
        LOG("%s GetAccessToken: no refresh token", LogTag());
        RecordAuthFailure("No refresh token stored");
        return {};
    }

    if (m_refreshing) {
        if (!m_refreshCv.wait_for(lock, std::chrono::seconds(30),
                                   [this] { return !m_refreshing; })) {
            LOG("%s GetAccessToken: timed out waiting for in-flight refresh", LogTag());
            return {};
        }
        if (TokenValid()) return m_tok.access;
        LOG("%s GetAccessToken: other thread refresh failed", LogTag());
        return {};
    }

    if (m_lastRefreshFailTime > 0 &&
        (int64_t)time(nullptr) - m_lastRefreshFailTime < REFRESH_BACKOFF_SECS) {
        LOG("%s GetAccessToken: in backoff period", LogTag());
        return {};
    }

    m_refreshing = true;
    struct RefreshGuard {
        std::unique_lock<std::mutex>& lk;
        bool& flag;
        std::condition_variable& cv;
        ~RefreshGuard() {
            if (!lk.owns_lock()) lk.lock();
            flag = false;
            cv.notify_all();
        }
    } guard{lock, m_refreshing, m_refreshCv};
    lock.unlock();

    bool ok = RefreshAccessToken();

    lock.lock();
    if (!ok) return {};
    return m_tok.access;
}

// ── Transport delegation ───────────────────────────────────────────────────

HttpResp CloudProviderBase::Request(const char* method, const char* host,
                                     const std::string& path,
                                     const std::string& body,
                                     const std::vector<std::string>& hdrs) {
    if (!m_transport || !m_transport->IsReady()) return {};
    return m_transport->Request(method, host, path, body, hdrs);
}

HttpResp CloudProviderBase::RequestUrl(const char* method, const std::string& fullUrl,
                                        const std::string& body,
                                        const std::vector<std::string>& hdrs) {
    if (!m_transport || !m_transport->IsReady()) return {};
    return m_transport->RequestUrl(method, fullUrl, body, hdrs);
}

HttpResp CloudProviderBase::AuthenticatedGetWithRedirect(const std::string& path) {
    auto token = GetAccessToken();
    if (token.empty()) return {};
    if (!m_transport || !m_transport->IsReady()) return {};

    ThrottleApiCall();
    std::string authHeader = "Authorization: Bearer " + token;
    return m_transport->AuthenticatedGetWithRedirect(ApiHost(), path, authHeader);
}

// ── API request with retry ─────────────────────────────────────────────────

HttpResp CloudProviderBase::ApiGet(const std::string& path) {
    return ApiRequest("GET", path, {}, {});
}

HttpResp CloudProviderBase::ApiRequest(const char* method, const std::string& path,
                                        const std::string& body,
                                        const std::string& contentType) {
    // Exponential backoff with jitter: base 1s, factor 2x, up to 5 attempts.
    // Retries on rate-limit (429 / 403+rateLimitExceeded) AND timeout (HTTP 0).
    static constexpr int kMaxAttempts = 5;
    static thread_local std::mt19937 rng{std::random_device{}()};

    HttpResp lastResp;
    bool lastTimedOut = false;
    bool retriedUnauthorized = false;
    for (int attempt = 0; attempt < kMaxAttempts; ++attempt) {
        if (attempt > 0 && lastTimedOut) {
            // Rate limits are paced by the shared cooldown in ThrottleApiCall();
            // only plain timeouts need their own per-call backoff.
            int baseMs = 1000 * (1 << (attempt - 1));
            int jitter = std::uniform_int_distribution<int>(0, baseMs / 2)(rng);
            int delayMs = baseMs + jitter;
            LOG("%s Backoff %s %s: attempt %d, waiting %dms",
                LogTag(), method, path.c_str(), attempt + 1, delayMs);
            std::this_thread::sleep_for(std::chrono::milliseconds(delayMs));
        }
        auto token = GetAccessToken();
        if (token.empty()) {
            LOG("%s ApiRequest: no access token for %s %s", LogTag(), method, path.c_str());
            return {};
        }
        ThrottleApiCall();
        std::vector<std::string> hdrs = {"Authorization: Bearer " + token};
        if (!contentType.empty())
            hdrs.push_back("Content-Type: " + contentType);
        {
            Telemetry::ScopedRequest reqScope;
            lastResp = Request(method, ApiHost(), path, body, hdrs);
        }
        if (!body.empty()) Telemetry::AddBytesUploaded(body.size());
        if (!lastResp.body.empty()) Telemetry::AddBytesDownloaded(lastResp.body.size());
        // A rejected TLS handshake or untrusted certificate fails identically on every attempt.
        if (lastResp.tlsFailure) {
            LOG("%s TLS failure for %s %s, not retrying", LogTag(), method, path.c_str());
            return lastResp;
        }
        // HTTP 401: access token was rejected/revoked before expiresAt. Force-refresh once.
        if (lastResp.status == 401) {
            if (!retriedUnauthorized) {
                retriedUnauthorized = true;
                LOG("%s HTTP 401 on %s %s -- forcing token refresh", LogTag(), method, path.c_str());
                auto refreshed = ForceRefreshAccessToken();
                if (!refreshed.empty()) {
                    lastTimedOut = false;
                    continue;
                }
                return lastResp;
            }
            RecordAuthFailure("HTTP 401 Unauthorized (session expired or revoked)");
            return lastResp;
        }
        bool rateLimited = IsRateLimited(lastResp.status, lastResp.body);
        bool timedOut = (lastResp.status == 0);
        lastTimedOut = timedOut;
        if (!rateLimited && !timedOut) return lastResp;
        if (rateLimited) {
            g_rateLimitHits.fetch_add(1, std::memory_order_relaxed);
            Telemetry::IncRateLimitHit();
            Telemetry::RecordEvent("warn", std::string(LogTag()) + " Rate limited (" + method + " HTTP " + std::to_string(lastResp.status) + "), retrying");
            NoteRateLimit(lastResp, attempt);
        }
        LOG("%s %s (%s attempt %d, HTTP %d), retrying",
            LogTag(), rateLimited ? "Rate limited" : "Timeout",
            method, attempt + 1, lastResp.status);
    }
    Telemetry::IncRetriesExhausted();
    Telemetry::RecordEvent("error", std::string(LogTag()) + " Retries exhausted (" + method + " HTTP " + std::to_string(lastResp.status) + ")");
    LOG("%s Retries exhausted for %s %s (HTTP %d)", LogTag(), method, path.c_str(), lastResp.status);
    return lastResp;
}

// ── Init / Shutdown / IsAuthenticated ──────────────────────────────────────

bool CloudProviderBase::InitSession(const std::string& tokenPath) {
    m_tokenPath = tokenPath;

    m_tokenStore = CreateTokenStore();
    m_transport = CreateHttpTransport(LogTag());

    if (!m_transport->Init()) {
        LOG("%s Transport init failed", LogTag());
        return false;
    }

    if (LoadTokens()) {
        LOG("%s Tokens loaded from %s", LogTag(), tokenPath.c_str());
    } else {
        LOG("%s No tokens at %s -- authenticate via the CloudRedirect UI",
            LogTag(), tokenPath.c_str());
    }
    return true;
}

bool CloudProviderBase::Init(const std::string& configPath) {
    if (m_initialized) return true;
    m_initialized = InitSession(configPath);
    if (m_initialized)
        LOG("%s Initialized (tokens: %s)", ProviderTag(), configPath.c_str());
    else
        LOG("%s Init failed", ProviderTag());
    return m_initialized;
}

void CloudProviderBase::Shutdown() {
    {
        std::lock_guard<std::mutex> lock(m_mtx);
        m_initialized = false;
        std::fill(m_tok.access.begin(), m_tok.access.end(), '\0');
        std::fill(m_tok.refresh.begin(), m_tok.refresh.end(), '\0');
        std::fill(m_tok.clientSecret.begin(), m_tok.clientSecret.end(), '\0');
        m_tok.access.clear();
        m_tok.refresh.clear();
        m_tok.clientSecret.clear();
    }
    // Transport stays alive until unique_ptr destructor (after inflight drain).
    LOG("%s Shutdown", ProviderTag());
}

bool CloudProviderBase::IsAuthenticated() const {
    std::lock_guard<std::mutex> lock(m_mtx);
    return m_initialized && !m_tok.refresh.empty();
}
