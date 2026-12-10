#pragma once

#include <atomic>
#include <cstdint>
#include <string>

namespace Telemetry {

void SetProviderName(const std::string& name);

void AddBytesDownloaded(uint64_t bytes);
void AddBytesUploaded(uint64_t bytes);
void IncCacheHit();
void IncCloudFetch();
void IncRateLimitHit();
void IncRetriesExhausted();

void BeginRequest();
void EndRequest();
void BeginDownload();
void EndDownload();
void BeginUpload();
void EndUpload();

struct ScopedRequest {
    ScopedRequest() { BeginRequest(); }
    ~ScopedRequest() { EndRequest(); }
};

struct ScopedDownload {
    uint64_t id;
    ScopedDownload(uint32_t appId, const std::string& target);
    ~ScopedDownload();
};

struct ScopedUpload {
    uint64_t id;
    ScopedUpload(uint32_t appId, const std::string& target);
    ~ScopedUpload();
};

// level: "info", "warn", "error"
void RecordEvent(const char* level, const std::string& message);

// Returns a JSON snapshot for GET /telemetry.
std::string SerializeJson();

} // namespace Telemetry
