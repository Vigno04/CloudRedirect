#pragma once

#include <cstdint>
#include <map>
#include <string>
#include <unordered_map>
#include <vector>

namespace CloudRedirectV4 {

static constexpr int kCurrentFormatVersion = 4;
static constexpr size_t kDefaultRetentionCount = 15;
static constexpr size_t kRecentSnapshotsInHead = 20;

// Validates a single path segment (no empty, '.', '..', slashes, ':', or control chars).
inline bool IsSafePathSegment(const std::string& seg) {
    if (seg.empty() || seg == "." || seg == "..") return false;
    for (char c : seg) {
        unsigned char uc = static_cast<unsigned char>(c);
        if (uc < 0x20 || c == '/' || c == '\\' || c == ':') return false;
    }
    return true;
}

// Identifies a game inside the unified v4 layout:
// systems/<system>/<profile>/<gameId>/
struct GameKey {
    std::string system;   // e.g. "steam", "switch", "switch2", "ps2"
    std::string profile;  // e.g. "342344800" (steam) or "main" (switch)
    std::string gameId;   // e.g. "2893570" (steam) or "0100F2C0115B6000" (switch)

    bool valid() const {
        return IsSafePathSegment(system) &&
               IsSafePathSegment(profile) &&
               IsSafePathSegment(gameId);
    }
};

struct BlobFileEntry {
    std::string sha256;          // 64-char lowercase hex of uncompressed bytes
    std::string sha1;            // optional 40-char lowercase hex SHA-1 (for Steam changelist matching)
    uint64_t size = 0;           // uncompressed size in bytes
    uint64_t storedSize = 0;     // size on cloud (compressed or raw)
    bool compressed = false;     // true if stored as blobs/<sha256>.z
    uint64_t timestamp = 0;      // Unix timestamp (seconds)
};

// Lightweight summary embedded in state.json so the UI can show timeline in 1 GET.
struct SnapshotSummary {
    uint64_t cn = 0;
    uint64_t parentCn = 0;
    uint64_t timestamp = 0;
    std::string deviceId;
    std::string deviceName;
    std::string platform;        // "windows", "linux", "android", "mac"
    std::string source;          // "steam", "gamenative", "eden", "manual", "migration"
    bool pinned = false;
    std::string note;
    uint32_t fileCount = 0;
    uint64_t totalBytes = 0;
};

// Full immutable commit stored at snapshots/<000001>.json
struct Snapshot {
    uint64_t cn = 0;
    uint64_t parentCn = 0;
    uint64_t timestamp = 0;
    std::string deviceId;
    std::string deviceName;
    std::string platform;
    std::string source;
    bool pinned = false;
    std::string note;
    std::map<std::string, BlobFileEntry> files; // relPath -> entry

    SnapshotSummary ToSummary() const {
        SnapshotSummary s;
        s.cn = cn;
        s.parentCn = parentCn;
        s.timestamp = timestamp;
        s.deviceId = deviceId;
        s.deviceName = deviceName;
        s.platform = platform;
        s.source = source;
        s.pinned = pinned;
        s.note = note;
        s.fileCount = static_cast<uint32_t>(files.size());
        uint64_t total = 0;
        for (const auto& [_, f] : files) total += f.size;
        s.totalBytes = total;
        return s;
    }
};

// HEAD state stored at systems/<system>/<profile>/<gameId>/state.json
struct V4GameState {
    int schemaVersion = kCurrentFormatVersion;
    uint64_t cn = 0;
    uint64_t parentCn = 0;
    uint64_t updatedAt = 0;
    std::string deviceId;
    std::string deviceName;
    std::string platform;
    std::string source;
    std::string title; // human-readable game title if known

    // Steam-specific metadata folded into state.json (eliminates extra Drive GETs)
    std::vector<std::string> rootTokens;
    std::map<std::string, std::string> fileTokens;

    std::map<std::string, BlobFileEntry> files;
    std::vector<SnapshotSummary> recentSnapshots;
};

struct DeviceInfo {
    std::string deviceId;
    std::string deviceName;
    std::string platform; // "windows", "linux", "android", "mac"
    uint64_t lastSeen = 0;
};

// Canonical desktop device identity shared across Steam hook DLL and CLI/UI.
DeviceInfo GetLocalDesktopDevice();

struct ProfileInfo {
    std::string system;
    std::string profileId;   // cloud profile id, e.g. "main" or "342344800"
    std::string displayName; // human-friendly name, e.g. "Main"
    // Maps "<deviceId>:<localProfileId>" -> true, or deviceId -> localProfileId
    std::map<std::string, std::string> deviceLocalIds; // deviceId -> localUuid
};

struct GameCatalogEntry {
    std::string system;
    std::string profile;
    std::string gameId;
    std::string title;
    uint64_t cn = 0;
    uint64_t updatedAt = 0;
    std::string deviceName;
    std::string platform;
    uint32_t fileCount = 0;
};

struct Registry {
    int formatVersion = kCurrentFormatVersion;
    uint64_t updatedAt = 0;
    std::map<std::string, DeviceInfo> devices; // deviceId -> DeviceInfo
    // key: "<system>/<profileId>"
    std::map<std::string, ProfileInfo> profiles;
    // key: "<system>/<profileId>/<gameId>" (catalog summary for 1-GET library load)
    std::map<std::string, GameCatalogEntry> games;
};

struct ActivitySession {
    std::string gameId;
    uint64_t startTs = 0;
    uint64_t endTs = 0;
    std::string deviceId;
    std::string platform;
    std::string source;
};

enum class CloudFormatKind {
    Empty,               // Fresh cloud root (no v3 or v4 files)
    V3,                  // Legacy numeric <accountId>/ folders found, no FORMAT_VERSION.txt
    V4,                  // FORMAT_VERSION.txt == 4
    MigrationInProgress, // MIGRATION_IN_PROGRESS.json present
    NewerUnsupported,    // FORMAT_VERSION.txt > 4 (client needs update)
    Error
};

struct CloudFormatCheck {
    CloudFormatKind kind = CloudFormatKind::Error;
    int detectedVersion = 0;
    std::vector<std::string> v3AccountIds;
    std::string error;
};

struct PushOptions {
    DeviceInfo device;
    std::string source = "manual";
    std::string note;
    std::string gameTitle;
    bool pinned = false;
    bool forceBypassGuardrails = false;
    bool enableCompression = true;
    size_t retentionCount = kDefaultRetentionCount;
};

struct PullResult {
    bool ok = false;
    bool hadNewer = false;
    uint64_t cloudCn = 0;
    int downloadedBlobs = 0;
    int skippedUnchanged = 0;
    std::string error;
};

struct PushResult {
    bool ok = false;
    bool guardrailTriggered = false;
    std::string guardrailReason;
    uint64_t newCn = 0;
    int uploadedBlobs = 0;
    int reusedBlobs = 0;
    int gcDeletedBlobs = 0;
    std::string error;
};

struct PendingProfileEntry {
    std::string system;
    std::string localProfileId;
    std::vector<std::string> gameIds;
    uint64_t updatedAt = 0;
};

struct MigrationState {
    uint32_t steamAccountId = 0;
    uint64_t startedAt = 0;
    std::vector<std::string> pendingAppIds;
    std::vector<std::string> completedAppIds;
    std::vector<std::string> failedAppIds;
};

} // namespace CloudRedirectV4
