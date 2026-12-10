#include "telemetry.h"
#include "json.h"

#include <chrono>
#include <ctime>
#include <deque>
#include <mutex>
#include <unordered_map>

namespace Telemetry {

namespace {

struct ActiveOp {
    uint64_t id = 0;
    std::string op;
    uint32_t appId = 0;
    std::string target;
    int64_t startedMs = 0;
};

struct EventItem {
    std::string time;
    std::string level;
    std::string message;
};

constexpr size_t kMaxRecentEvents = 50;

std::atomic<int>      g_activeRequests{0};
std::atomic<int>      g_activeDownloads{0};
std::atomic<int>      g_activeUploads{0};
std::atomic<uint64_t> g_bytesDownloaded{0};
std::atomic<uint64_t> g_bytesUploaded{0};
std::atomic<uint64_t> g_cacheHits{0};
std::atomic<uint64_t> g_cloudFetches{0};
std::atomic<uint64_t> g_rateLimitHits{0};
std::atomic<uint64_t> g_retriesExhausted{0};
std::atomic<uint64_t> g_nextOpId{1};

// Heap-backed to avoid static destruction order issues on DLL unload.
std::mutex& g_mtx = *new std::mutex();
std::string& g_providerName = *new std::string("Unknown");
std::unordered_map<uint64_t, ActiveOp>& g_activeOps = *new std::unordered_map<uint64_t, ActiveOp>();
std::deque<EventItem>& g_events = *new std::deque<EventItem>();
const int64_t g_startTimeMs = std::chrono::duration_cast<std::chrono::milliseconds>(
    std::chrono::steady_clock::now().time_since_epoch()).count();

int64_t NowSteadyMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

std::string CurrentTimeString() {
    auto now = std::chrono::system_clock::now();
    std::time_t t = std::chrono::system_clock::to_time_t(now);
    std::tm tmBuf{};
#ifdef _WIN32
    localtime_s(&tmBuf, &t);
#else
    localtime_r(&t, &tmBuf);
#endif
    char buf[16];
    snprintf(buf, sizeof(buf), "%02d:%02d:%02d", tmBuf.tm_hour, tmBuf.tm_min, tmBuf.tm_sec);
    return buf;
}

uint64_t RegisterOp(const char* op, uint32_t appId, const std::string& target) {
    uint64_t id = g_nextOpId.fetch_add(1, std::memory_order_relaxed);
    std::lock_guard<std::mutex> lk(g_mtx);
    g_activeOps[id] = { id, op, appId, target, NowSteadyMs() };
    return id;
}

void UnregisterOp(uint64_t id) {
    std::lock_guard<std::mutex> lk(g_mtx);
    g_activeOps.erase(id);
}

} // namespace

void SetProviderName(const std::string& name) {
    std::lock_guard<std::mutex> lk(g_mtx);
    g_providerName = name;
}

void AddBytesDownloaded(uint64_t bytes) { g_bytesDownloaded.fetch_add(bytes, std::memory_order_relaxed); }
void AddBytesUploaded(uint64_t bytes)   { g_bytesUploaded.fetch_add(bytes, std::memory_order_relaxed); }
void IncCacheHit()                      { g_cacheHits.fetch_add(1, std::memory_order_relaxed); }
void IncCloudFetch()                    { g_cloudFetches.fetch_add(1, std::memory_order_relaxed); }
void IncRateLimitHit()                  { g_rateLimitHits.fetch_add(1, std::memory_order_relaxed); }
void IncRetriesExhausted()              { g_retriesExhausted.fetch_add(1, std::memory_order_relaxed); }

void BeginRequest()  { g_activeRequests.fetch_add(1, std::memory_order_relaxed); }
void EndRequest()    { g_activeRequests.fetch_sub(1, std::memory_order_relaxed); }
void BeginDownload() { g_activeDownloads.fetch_add(1, std::memory_order_relaxed); }
void EndDownload()   { g_activeDownloads.fetch_sub(1, std::memory_order_relaxed); }
void BeginUpload()   { g_activeUploads.fetch_add(1, std::memory_order_relaxed); }
void EndUpload()     { g_activeUploads.fetch_sub(1, std::memory_order_relaxed); }

ScopedDownload::ScopedDownload(uint32_t appId, const std::string& target) {
    BeginDownload();
    id = RegisterOp("download", appId, target);
}
ScopedDownload::~ScopedDownload() {
    UnregisterOp(id);
    EndDownload();
}

ScopedUpload::ScopedUpload(uint32_t appId, const std::string& target) {
    BeginUpload();
    id = RegisterOp("upload", appId, target);
}
ScopedUpload::~ScopedUpload() {
    UnregisterOp(id);
    EndUpload();
}

void RecordEvent(const char* level, const std::string& message) {
    std::lock_guard<std::mutex> lk(g_mtx);
    if (g_events.size() >= kMaxRecentEvents)
        g_events.pop_front();
    g_events.push_back({ CurrentTimeString(), level ? level : "info", message });
}

std::string SerializeJson() {
    Json::Value root = Json::Object();
    int64_t nowMs = NowSteadyMs();
    root.objVal["uptime_ms"] = Json::Number((double)(nowMs - g_startTimeMs));
    root.objVal["active_requests"] = Json::Number((double)g_activeRequests.load(std::memory_order_relaxed));
    root.objVal["active_downloads"] = Json::Number((double)g_activeDownloads.load(std::memory_order_relaxed));
    root.objVal["active_uploads"] = Json::Number((double)g_activeUploads.load(std::memory_order_relaxed));
    root.objVal["bytes_downloaded"] = Json::Number((double)g_bytesDownloaded.load(std::memory_order_relaxed));
    root.objVal["bytes_uploaded"] = Json::Number((double)g_bytesUploaded.load(std::memory_order_relaxed));
    root.objVal["cache_hits"] = Json::Number((double)g_cacheHits.load(std::memory_order_relaxed));
    root.objVal["cloud_fetches"] = Json::Number((double)g_cloudFetches.load(std::memory_order_relaxed));
    root.objVal["rate_limit_hits"] = Json::Number((double)g_rateLimitHits.load(std::memory_order_relaxed));
    root.objVal["retries_exhausted"] = Json::Number((double)g_retriesExhausted.load(std::memory_order_relaxed));

    Json::Value ops = Json::Array();
    Json::Value evs = Json::Array();
    {
        std::lock_guard<std::mutex> lk(g_mtx);
        root.objVal["provider"] = Json::String(g_providerName);

        for (const auto& [id, op] : g_activeOps) {
            Json::Value o = Json::Object();
            o.objVal["op"] = Json::String(op.op);
            o.objVal["app_id"] = Json::Number((double)op.appId);
            o.objVal["target"] = Json::String(op.target);
            o.objVal["elapsed_ms"] = Json::Number((double)(nowMs - op.startedMs));
            ops.arrVal.push_back(std::move(o));
        }

        for (const auto& ev : g_events) {
            Json::Value e = Json::Object();
            e.objVal["time"] = Json::String(ev.time);
            e.objVal["level"] = Json::String(ev.level);
            e.objVal["message"] = Json::String(ev.message);
            evs.arrVal.push_back(std::move(e));
        }
    }

    root.objVal["active_ops"] = std::move(ops);
    root.objVal["events"] = std::move(evs);
    return Json::Stringify(root);
}

} // namespace Telemetry
