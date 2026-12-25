#include "manifest_store.h"
#include "cloud_storage.h"
#include "cloud_metadata_paths.h"
#include "file_util.h"
#include "json.h"
#include "log.h"

#include <filesystem>
#include <fstream>
#include <sstream>

using CloudIntercept::kManifestFilename;
using CloudIntercept::kLegacyManifestFilename;
using CloudIntercept::kDeletedFilename;
using CloudIntercept::kLegacyDeletedFilename;
using CloudIntercept::kRootTokenFilename;
using CloudIntercept::kLegacyRootTokenFilename;
using CloudIntercept::kFileTokensFilename;
using CloudIntercept::kLegacyFileTokensFilename;

namespace CloudStorage {
namespace {

// Provider ref + local root, set by ManifestStore_Init.
static ICloudProvider*                     g_manifestProvider = nullptr;
static std::string                        g_manifestLocalRoot;

// In-memory manifest cache; avoids repeated disk reads during download bursts.
struct CachedManifest {
    Manifest manifest;
    bool valid = false;
};
static std::mutex g_manifestCacheMutex;
static std::unordered_map<uint64_t, CachedManifest> g_manifestCache;

static uint64_t ManifestCacheKey(uint32_t accountId, uint32_t appId) {
    return (static_cast<uint64_t>(accountId) << 32) | appId;
}

static bool TryGetCachedManifest(uint32_t accountId, uint32_t appId, Manifest& out) {
    std::lock_guard<std::mutex> lock(g_manifestCacheMutex);
    auto it = g_manifestCache.find(ManifestCacheKey(accountId, appId));
    if (it != g_manifestCache.end() && it->second.valid) {
        out = it->second.manifest;
        return true;
    }
    return false;
}

static void SetCachedManifest(uint32_t accountId, uint32_t appId, const Manifest& manifest) {
    std::lock_guard<std::mutex> lock(g_manifestCacheMutex);
    auto& entry = g_manifestCache[ManifestCacheKey(accountId, appId)];
    entry.manifest = manifest;
    entry.valid = true;
}

static std::string ManifestLocalPath(uint32_t accountId, uint32_t appId) {
    return g_manifestLocalRoot + "storage" + std::string(kPathSepStr)
        + std::to_string(accountId) + std::string(kPathSepStr)
        + std::to_string(appId) + std::string(kPathSepStr) + kManifestFilename;
}

static std::string ShaToHex(const std::vector<uint8_t>& sha) {
    std::string hex;
    hex.reserve(sha.size() * 2);
    for (uint8_t b : sha) {
        char buf[3];
        snprintf(buf, sizeof(buf), "%02x", b);
        hex += buf;
    }
    return hex;
}

static std::vector<uint8_t> HexToSha(const std::string& hex) {
    constexpr size_t kMaxShaHexLength = 40;
    if (hex.size() > kMaxShaHexLength) {
        LOG("[ManifestStore] HexToSha: hex string too long (%zu bytes)", hex.size());
        return {};
    }
    std::vector<uint8_t> sha;
    sha.reserve(hex.size() / 2);
    for (size_t i = 0; i + 1 < hex.size(); i += 2) {
        unsigned int b;
        if (sscanf(hex.c_str() + i, "%02x", &b) == 1) {
            sha.push_back((uint8_t)b);
        }
    }
    return sha;
}

static Manifest ParseManifestObject(const Json::Value& root) {
    Manifest result;
    constexpr size_t MAX_MANIFEST_ENTRIES = 100000;
    if (root.type != Json::Type::Object) return result;

    for (const auto& [filename, entry] : root.objVal) {
        if (result.size() >= MAX_MANIFEST_ENTRIES) {
            LOG("[ManifestStore] ParseManifestObject: entry limit reached (%zu), rejecting manifest",
                MAX_MANIFEST_ENTRIES);
            result.clear();
            return result;
        }
        if (entry.type != Json::Type::Object) continue;

        ManifestEntry me;
        if (entry.has("sha"))   me.sha      = HexToSha(entry["sha"].str());
        if (entry.has("ts"))    me.timestamp = (uint64_t)entry["ts"].integer();
        if (entry.has("size"))  me.size     = (uint64_t)entry["size"].integer();
        result[filename] = std::move(me);
    }
    return result;
}

static Manifest ParseManifestJson(const std::string& json) {
    if (json.empty()) return {};

    auto root = Json::Parse(json);
    if (root.type != Json::Type::Object) {
        LOG("[ManifestStore] ParseManifestJson: invalid JSON (type=%d, len=%zu)",
            (int)root.type, json.size());
        return {};
    }
    return ParseManifestObject(root);
}

static std::string ManifestToJson(const Manifest& manifest) {
    Json::Value root = Json::Object();
    for (const auto& [filename, entry] : manifest) {
        Json::Value obj = Json::Object();
        obj.objVal["sha"]  = Json::String(ShaToHex(entry.sha));
        obj.objVal["ts"]   = Json::Number((double)entry.timestamp);
        obj.objVal["size"] = Json::Number((double)entry.size);
        root.objVal[filename] = std::move(obj);
    }
    return Json::Stringify(root);
}

} // namespace

void ManifestStore_Init(const std::string& localRoot, ICloudProvider* provider) {
    g_manifestLocalRoot = localRoot;
    g_manifestProvider = provider;
    {
        std::lock_guard<std::mutex> lock(g_manifestCacheMutex);
        g_manifestCache.clear();
    }
    LOG("[ManifestStore] Initialized at %s", localRoot.c_str());
}

ManifestFetchResult FetchCloudManifest(uint32_t accountId, uint32_t appId) {
    InflightSyncScope guard;
    if (!guard) return { ManifestFetchStatus::FetchFailed, {} };
    if (!g_manifestProvider || !g_manifestProvider->IsAuthenticated())
        return { ManifestFetchStatus::FetchFailed, {} };

    std::vector<uint8_t> data;
    bool usedLegacy = false;
    if (!DownloadCloudMetadataWithLegacyFallback(accountId, appId,
            kManifestFilename, kLegacyManifestFilename, data, &usedLegacy)) {
        // Distinguish "file doesn't exist" from "network/download error" so callers
        // can handle the migration case (CN exists but manifest was never published).
        auto canonicalPath = CloudMetadataPath(accountId, appId, kManifestFilename);
        auto existsStatus = g_manifestProvider->CheckExists(canonicalPath);
        if (existsStatus == ICloudProvider::ExistsStatus::Missing) {
            LOG("[ManifestStore] FetchCloudManifest app %u: manifest does not exist on provider", appId);
            return { ManifestFetchStatus::NotFound, {} };
        }
        LOG("[ManifestStore] FetchCloudManifest app %u: manifest download failed", appId);
        return { ManifestFetchStatus::FetchFailed, {} };
    }

    constexpr size_t MAX_MANIFEST_SIZE = 16 * 1024 * 1024;
    if (data.size() > MAX_MANIFEST_SIZE) {
        LOG("[ManifestStore] FetchCloudManifest app %u: manifest too large (%zu bytes), rejecting",
            appId, data.size());
        return { ManifestFetchStatus::ParseFailed, {} };
    }

    std::string json(data.begin(), data.end());
    auto root = Json::Parse(json);
    if (usedLegacy) {
        if (root.type == Json::Type::Object &&
            UploadCloudMetadataText(accountId, appId, kManifestFilename, json)) {
            RemoveCloudMetadataIfPresent(accountId, appId, kLegacyManifestFilename);
        } else if (root.type == Json::Type::Object) {
            LOG("[ManifestStore] FetchCloudManifest app %u: failed to migrate legacy cloud manifest",
                appId);
        }
    } else {
        RemoveCloudMetadataIfPresent(accountId, appId, kLegacyManifestFilename);
    }

    RemoveCloudMetadataIfPresent(accountId, appId, kDeletedFilename);
    RemoveCloudMetadataIfPresent(accountId, appId, kLegacyDeletedFilename);
    RemoveLegacyCloudMetadataIfCanonicalExists(accountId, appId,
                                              kRootTokenFilename, kLegacyRootTokenFilename);
    RemoveLegacyCloudMetadataIfCanonicalExists(accountId, appId,
                                              kFileTokensFilename, kLegacyFileTokensFilename);

    if (root.type != Json::Type::Object) {
        LOG("[ManifestStore] FetchCloudManifest app %u: manifest blob is not valid JSON object (type=%d, len=%zu)",
            appId, (int)root.type, json.size());
        return { ManifestFetchStatus::ParseFailed, {} };
    }

    auto manifest = ParseManifestObject(root);
    LOG("[ManifestStore] FetchCloudManifest app %u: loaded %zu files from cloud manifest",
        appId, manifest.size());
    return { ManifestFetchStatus::Ok, std::move(manifest) };
}

bool SaveManifestLocal(uint32_t accountId, uint32_t appId, const Manifest& manifest) {
    Manifest cleanedManifest;
    for (const auto& [filename, entry] : manifest) {
        if (CloudIntercept::IsInternalMetadataFile(filename)) {
            LOG("[ManifestStore] SaveManifestLocal app %u: stripping internal metadata '%s' from manifest",
                appId, filename.c_str());
            continue;
        }
        cleanedManifest[filename] = entry;
    }

    std::string json = ManifestToJson(cleanedManifest);
    std::string localPath = ManifestLocalPath(accountId, appId);
    {
        std::error_code ec;
        auto parentPath = std::filesystem::path(FileUtil::Utf8ToPath(localPath)).parent_path();
        std::filesystem::create_directories(parentPath, ec);
    }

    if (!FileUtil::AtomicWriteText(localPath, json)) {
        LOG("[ManifestStore] SaveManifestLocal app %u: failed to write local manifest", appId);
        return false;
    }
    SetCachedManifest(accountId, appId, cleanedManifest);

    LOG("[ManifestStore] SaveManifestLocal app %u: saved %zu files", appId, cleanedManifest.size());
    return true;
}

Manifest LoadLocalManifest(uint32_t accountId, uint32_t appId) {
    Manifest manifest;
    (void)TryLoadLocalManifest(accountId, appId, manifest);
    return manifest;
}

bool TryLoadLocalManifest(uint32_t accountId, uint32_t appId, Manifest& outManifest) {
    // Check in-memory cache first.
    if (TryGetCachedManifest(accountId, appId, outManifest)) return true;

    outManifest.clear();
    std::string localPath = ManifestLocalPath(accountId, appId);
    std::ifstream in(FileUtil::Utf8ToPath(localPath), std::ios::binary);
    if (!in) return false;

    in.seekg(0, std::ios::end);
    auto fileSize = in.tellg();
    constexpr size_t MAX_MANIFEST_SIZE = 16 * 1024 * 1024;
    if (fileSize == std::streampos(-1) || static_cast<size_t>(fileSize) > MAX_MANIFEST_SIZE) {
        LOG("[ManifestStore] LoadLocalManifest app %u: file too large or unreadable (%lld bytes)",
            appId, (long long)fileSize);
        in.close();
        return false;
    }
    in.seekg(0);

    std::string json((std::istreambuf_iterator<char>(in)), {});
    in.close();

    outManifest = ParseManifestJson(json);
    SetCachedManifest(accountId, appId, outManifest);
    LOG("[ManifestStore] LoadLocalManifest app %u: loaded %zu files", appId, outManifest.size());
    return true;
}

// Strip CAS SHA leaf: "subdir/file.sav/a1b2c3..." -> "subdir/file.sav"
static std::string StripCasShaLeaf(const std::string& name) {
    size_t lastSlash = name.rfind('/');
    if (lastSlash == std::string::npos || lastSlash == 0) return name;
    std::string leaf = name.substr(lastSlash + 1);
    if (leaf.size() == 40 && leaf.find_first_not_of("0123456789abcdef") == std::string::npos)
        return name.substr(0, lastSlash);
    return name;
}

Manifest BuildManifestFromLocalBlobs(uint32_t accountId, uint32_t appId) {
    Manifest manifest;
    auto files = LocalStorage::GetFileList(accountId, appId);
    for (const auto& fe : files) {
        if (CloudIntercept::IsReservedBlobFilename(fe.filename)) continue;
        std::string key = StripCasShaLeaf(fe.filename);
        ManifestEntry entry;
        entry.sha = fe.sha;
        entry.timestamp = fe.timestamp;
        entry.size = fe.rawSize;
        // CAS dedup: if multiple SHAs exist for same file, keep largest (latest upload).
        auto it = manifest.find(key);
        if (it != manifest.end() && it->second.size >= entry.size) continue;
        manifest[key] = std::move(entry);
    }
    LOG("[ManifestStore] BuildManifestFromLocalBlobs app %u: built with %zu files",
        appId, manifest.size());
    return manifest;
}

bool UpdateManifestEntry(uint32_t accountId, uint32_t appId,
                         const std::string& filename,
                         const std::vector<uint8_t>& sha,
                         uint64_t timestamp, uint64_t size) {
    if (CloudIntercept::IsReservedBlobFilename(filename)) {
        LOG("[ManifestStore] UpdateManifestEntry app %u: rejecting reserved name '%s'",
            appId, filename.c_str());
        return true;
    }

    auto mtx = AcquireAppSyncMutex(accountId, appId);
    std::lock_guard<std::mutex> lock(*mtx);

    Manifest manifest;
    TryLoadLocalManifest(accountId, appId, manifest);

    ManifestEntry entry;
    entry.sha = sha;
    entry.timestamp = timestamp;
    entry.size = size;
    manifest[filename] = std::move(entry);

    return SaveManifestLocal(accountId, appId, manifest);
}

bool RemoveManifestEntry(uint32_t accountId, uint32_t appId,
                         const std::string& filename) {
    auto mtx = AcquireAppSyncMutex(accountId, appId);
    std::lock_guard<std::mutex> lock(*mtx);

    Manifest manifest;
    if (!TryLoadLocalManifest(accountId, appId, manifest)) return true;

    auto it = manifest.find(filename);
    if (it == manifest.end()) return true;
    manifest.erase(it);
    return SaveManifestLocal(accountId, appId, manifest);
}

static std::string ManifestSnapshotFilename(uint32_t accountId, uint32_t appId,
                                            uint64_t cn) {
    return LocalStorage::GetAppPath(accountId, appId) +
        "manifest." + std::to_string(cn) + ".cloudredirect";
}

static Manifest LoadManifestSnapshotInternal(uint32_t accountId, uint32_t appId,
                                              uint64_t cn) {
    std::string path = ManifestSnapshotFilename(accountId, appId, cn);
    std::ifstream f(FileUtil::Utf8ToPath(path), std::ios::binary);
    if (!f) return {};

    f.seekg(0, std::ios::end);
    auto sz = f.tellg();
    if (sz <= 0 || static_cast<size_t>(sz) > 16 * 1024 * 1024) return {};
    f.seekg(0);
    std::string json(static_cast<size_t>(sz), '\0');
    f.read(json.data(), sz);
    auto bytesRead = f.gcount();
    if (bytesRead != static_cast<std::streamsize>(sz))
        json.resize(static_cast<size_t>(bytesRead));
    return ParseManifestJson(json);
}

static void PruneOldManifestSnapshots(uint32_t accountId, uint32_t appId,
                                       uint64_t currentCN, int keepCount) {
    if (keepCount <= 0 || currentCN <= static_cast<uint64_t>(keepCount)) return;
    // Only prune the single snapshot that just fell off the retention window
    // instead of iterating from CN=1 (which is O(CN) per save).
    uint64_t toPrune = currentCN - static_cast<uint64_t>(keepCount);
    std::string path = ManifestSnapshotFilename(accountId, appId, toPrune);
    std::error_code ec;
    std::filesystem::remove(FileUtil::Utf8ToPath(path), ec);
}

void SaveManifestSnapshot(uint32_t accountId, uint32_t appId, uint64_t cn) {
    Manifest manifest = LoadLocalManifest(accountId, appId);
    std::string json = ManifestToJson(manifest);
    std::string path = ManifestSnapshotFilename(accountId, appId, cn);
    if (FileUtil::AtomicWriteText(path, json)) {
        PruneOldManifestSnapshots(accountId, appId, cn, 100);
    } else {
        LOG("[ManifestStore] SaveManifestSnapshot app %u CN=%llu: write failed, skipping prune",
            appId, (unsigned long long)cn);
    }
}

bool ManifestSnapshotExists(uint32_t accountId, uint32_t appId, uint64_t cn) {
    std::error_code ec;
    return std::filesystem::exists(
        FileUtil::Utf8ToPath(ManifestSnapshotFilename(accountId, appId, cn)), ec) && !ec;
}

ManifestDelta ComputeManifestDelta(uint32_t accountId, uint32_t appId,
                                    uint64_t clientCN, uint64_t serverCN,
                                    const Manifest& serverManifest) {
    ManifestDelta delta;
    delta.serverCN = serverCN;

    // serverCN < clientCN: cloud is behind (failed batch). Return empty delta so
    // Steam doesn't overwrite newer local saves.
    if (serverCN < clientCN) {
        return delta;  // empty files → caller serves empty delta (0 files)
    }

    bool snapshotExists = ManifestSnapshotExists(accountId, appId, clientCN);
    Manifest baseline = snapshotExists
        ? LoadManifestSnapshotInternal(accountId, appId, clientCN)
        : Manifest{};
    // Treat corrupt snapshot as missing; empty "{}" is valid.
    if (snapshotExists && baseline.empty()) {
        std::string snapPath = ManifestSnapshotFilename(accountId, appId, clientCN);
        std::error_code szEc;
        auto snapSize = std::filesystem::file_size(FileUtil::Utf8ToPath(snapPath), szEc);
        if (szEc || snapSize < 2) {
            snapshotExists = false;
        }
        // or corrupt JSON. If it's "{}", baseline is correctly empty.
    }
    Manifest current;
    if (serverCN == clientCN) {
        if (!snapshotExists) {
            // Snapshot missing at this CN -- can't verify "already synced."
            // Signal to caller: fall back to full manifest.
            delta.serverCN = 0;
        }
        return delta;
    }
    // Can't compute deletions without baseline snapshot.
    if (!snapshotExists) {
        delta.serverCN = 0;
        return delta;
    }
    // Use the authoritative server manifest when available; fall back to local.
    if (!serverManifest.empty()) {
        current = serverManifest;
    } else {
        current = LoadLocalManifest(accountId, appId);
    }
    if (current.empty()) return delta;

    // Find new/modified entries: in current but not in baseline, or changed
    for (const auto& [name, entry] : current) {
        if (CloudIntercept::IsReservedBlobFilename(name)) continue;
        auto it = baseline.find(name);
        if (it == baseline.end() || it->second.sha != entry.sha) {
            ManifestDelta::FileChange fc;
            fc.filename = name;
            fc.sha = entry.sha;
            fc.timestamp = entry.timestamp;
            fc.size = entry.size;
            fc.deleted = false;
            delta.files.push_back(std::move(fc));
        }
    }

    // Find deleted entries: in baseline but not in current
    for (const auto& [name, entry] : baseline) {
        if (CloudIntercept::IsReservedBlobFilename(name)) continue;
        if (current.find(name) == current.end()) {
            ManifestDelta::FileChange fc;
            fc.filename = name;
            fc.deleted = true;
            delta.files.push_back(std::move(fc));
        }
    }

    return delta;
}

} // namespace CloudStorage
