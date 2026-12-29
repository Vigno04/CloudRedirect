#include "v4_sync_engine.h"
#include "v4_format.h"
#include "v4_paths.h"

#include "../file_util.h"
#include "../json.h"
#include "log.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <ctime>
#include <filesystem>
#include <fstream>
#include <mutex>
#include <set>
#include <sstream>
#include <thread>
#include <unordered_set>

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

namespace fs = std::filesystem;

namespace CloudRedirectV4 {

static std::string Sha1HexBytes(const std::vector<uint8_t>& data) {
    auto digest = FileUtil::SHA1(data.data(), data.size());
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out;
    out.reserve(digest.size() * 2);
    for (uint8_t b : digest) {
        out.push_back(kHex[(b >> 4) & 0xF]);
        out.push_back(kHex[b & 0xF]);
    }
    return out;
}

static uint64_t NowUnix() {
    return static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::seconds>(
            std::chrono::system_clock::now().time_since_epoch()).count());
}

static int UnixToYear(uint64_t ts) {
    std::time_t tt = static_cast<std::time_t>(ts);
    std::tm tmBuf{};
#ifdef _WIN32
    gmtime_s(&tmBuf, &tt);
#else
    gmtime_r(&tt, &tmBuf);
#endif
    return tmBuf.tm_year + 1900;
}

static bool IsAllDigits(const std::string& s) {
    if (s.empty()) return false;
    for (char c : s) {
        if (c < '0' || c > '9') return false;
    }
    return true;
}

static bool UploadString(ICloudProvider* prov, const std::string& path, const std::string& text) {
    return prov->Upload(path,
                        reinterpret_cast<const uint8_t*>(text.data()),
                        text.size());
}

static bool DownloadString(ICloudProvider* prov, const std::string& path, std::string& out) {
    std::vector<uint8_t> data;
    if (!prov->Download(path, data)) return false;
    out.assign(data.begin(), data.end());
    return true;
}

static bool ReadLocalFileBytes(const fs::path& p, std::vector<uint8_t>& out) {
    std::ifstream f(p, std::ios::binary | std::ios::ate);
    if (!f) return false;
    auto sz = f.tellg();
    if (sz < 0) return false;
    out.resize(static_cast<size_t>(sz));
    if (sz > 0) {
        f.seekg(0, std::ios::beg);
        f.read(reinterpret_cast<char*>(out.data()), sz);
        if (!f) return false;
    }
    return true;
}

static bool WriteLocalFileAtomic(const fs::path& p, const uint8_t* data, size_t len) {
    std::error_code ec;
    fs::create_directories(p.parent_path(), ec);
    if (ec) return false;

    fs::path tmp = p;
    tmp += ".cr_tmp";
    {
        std::ofstream f(tmp, std::ios::binary | std::ios::trunc);
        if (!f) return false;
        if (len > 0 && data) {
            f.write(reinterpret_cast<const char*>(data), static_cast<std::streamsize>(len));
        }
        f.flush();
        if (!f) {
            f.close();
            fs::remove(tmp, ec);
            return false;
        }
    }
    fs::rename(tmp, p, ec);
    if (ec) {
        // Windows fallback if destination exists
        fs::remove(p, ec);
        ec.clear();
        fs::rename(tmp, p, ec);
        if (ec) {
            fs::remove(tmp, ec);
            return false;
        }
    }
    return true;
}

static bool WriteLocalStringAtomic(const fs::path& p, const std::string& text) {
    return WriteLocalFileAtomic(p, reinterpret_cast<const uint8_t*>(text.data()), text.size());
}

static std::string LocalGameMetaPath(const std::string& localV4Root, const GameKey& key, const char* file) {
    std::string base = localV4Root;
    if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
    return base + Paths::GameRoot(key) + file;
}

// ============================================================================
// Format detection & initialization
// ============================================================================

CloudFormatCheck SyncEngine::DetectCloudFormat(ICloudProvider* prov) {
    CloudFormatCheck res;
    if (!prov || !prov->IsAuthenticated()) {
        res.kind = CloudFormatKind::Error;
        res.error = "Provider not authenticated";
        return res;
    }

    // 1. Check if a v3 -> v4 migration is still in progress FIRST (takes priority over FORMAT_VERSION.txt)
    std::string migText;
    if (DownloadString(prov, Paths::kMigrationInProgressFile, migText)) {
        res.kind = CloudFormatKind::MigrationInProgress;
        res.detectedVersion = 3;
        MigrationState mig;
        if (Format::DeserializeMigrationState(migText, mig) && mig.steamAccountId > 0) {
            res.v3AccountIds.push_back(std::to_string(mig.steamAccountId));
        }
        return res;
    }
    if (prov->HasAuthFailure()) {
        res.kind = CloudFormatKind::Error;
        res.error = "auth_expired: " + prov->LastAuthError();
        return res;
    }

    // 2. Fast check: FORMAT_VERSION.txt (1 GET)
    std::string verText;
    if (DownloadString(prov, Paths::kFormatVersionFile, verText)) {
        // Trim whitespace
        while (!verText.empty() && (verText.back() == '\r' || verText.back() == '\n' || verText.back() == ' '))
            verText.pop_back();
        int ver = 0;
        try {
            ver = std::stoi(verText);
        } catch (...) {
            res.kind = CloudFormatKind::Error;
            res.error = "Invalid FORMAT_VERSION.txt content: " + verText;
            return res;
        }
        res.detectedVersion = ver;
        if (ver == kCurrentFormatVersion) {
            res.kind = CloudFormatKind::V4;
        } else if (ver > kCurrentFormatVersion) {
            res.kind = CloudFormatKind::NewerUnsupported;
            res.error = "Cloud format version " + std::to_string(ver) +
                        " is newer than supported version " + std::to_string(kCurrentFormatVersion);
        } else {
            res.kind = CloudFormatKind::V3;
        }
        return res;
    }
    if (prov->HasAuthFailure()) {
        res.kind = CloudFormatKind::Error;
        res.error = "auth_expired: " + prov->LastAuthError();
        return res;
    }

    // Verify whether FORMAT_VERSION.txt is genuinely absent vs unreachable/auth-failed
    // so an offline phone or expired OAuth token is NEVER misreported as an empty cloud!
    auto verExists = prov->CheckExists(Paths::kFormatVersionFile);
    if (prov->HasAuthFailure()) {
        res.kind = CloudFormatKind::Error;
        res.error = "auth_expired: " + prov->LastAuthError();
        return res;
    }
    if (verExists == ICloudProvider::ExistsStatus::Error) {
        res.kind = CloudFormatKind::Error;
        res.error = "Could not reach cloud provider (network or server error)";
        return res;
    }
    if (verExists == ICloudProvider::ExistsStatus::Exists) {
        res.kind = CloudFormatKind::Error;
        res.error = "FORMAT_VERSION.txt exists but could not be downloaded";
        return res;
    }

    // 3. No FORMAT_VERSION.txt: check root folders for legacy v3 numeric <accountId>/ directories
    auto folders = prov->ListSubfolders("");
    if (prov->HasAuthFailure()) {
        res.kind = CloudFormatKind::Error;
        res.error = "auth_expired: " + prov->LastAuthError();
        return res;
    }
    bool hasSystems = false;
    for (const auto& f : folders) {
        if (f == "systems") hasSystems = true;
        else if (IsAllDigits(f)) res.v3AccountIds.push_back(f);
    }

    if (!res.v3AccountIds.empty()) {
        res.kind = CloudFormatKind::V3;
        res.detectedVersion = 3;
        return res;
    }

    if (hasSystems) {
        res.kind = CloudFormatKind::V4;
        res.detectedVersion = kCurrentFormatVersion;
        return res;
    }

    res.kind = CloudFormatKind::Empty;
    res.detectedVersion = 0;
    return res;
}

bool SyncEngine::InitV4Cloud(ICloudProvider* prov, const DeviceInfo& device) {
    if (!prov || !prov->IsAuthenticated()) return false;

    Registry reg;
    LoadRegistry(prov, reg); // merge if already present
    reg.formatVersion = kCurrentFormatVersion;
    reg.updatedAt = NowUnix();
    if (!device.deviceId.empty()) {
        DeviceInfo d = device;
        d.lastSeen = reg.updatedAt;
        reg.devices[d.deviceId] = std::move(d);
    }

    if (!SaveRegistry(prov, reg)) return false;
    if (!UploadString(prov, Paths::kReadmeFile, Format::BuildCloudReadmeText())) return false;
    if (!UploadString(prov, Paths::kFormatVersionFile, std::to_string(kCurrentFormatVersion) + "\n")) return false;
    return true;
}

// ============================================================================
// Registry & Profiles
// ============================================================================

bool SyncEngine::LoadRegistry(ICloudProvider* prov, Registry& out) {
    if (!prov || !prov->IsAuthenticated()) return false;
    std::string text;
    if (!DownloadString(prov, Paths::kRegistryFile, text)) return false;
    return Format::DeserializeRegistry(text, out);
}

bool SyncEngine::SaveRegistry(ICloudProvider* prov, const Registry& reg) {
    if (!prov || !prov->IsAuthenticated()) return false;
    return UploadString(prov, Paths::kRegistryFile, Format::SerializeRegistry(reg));
}

bool SyncEngine::UpsertProfile(ICloudProvider* prov, const ProfileInfo& profile, const DeviceInfo& device) {
    if (!prov || !prov->IsAuthenticated()) return false;
    if (profile.system.empty() || profile.profileId.empty()) return false;

    Registry reg;
    LoadRegistry(prov, reg);
    reg.updatedAt = NowUnix();
    if (!device.deviceId.empty()) {
        DeviceInfo d = device;
        d.lastSeen = reg.updatedAt;
        reg.devices[d.deviceId] = std::move(d);
    }

    std::string key = profile.system + "/" + profile.profileId;
    auto it = reg.profiles.find(key);
    if (it != reg.profiles.end()) {
        // Merge deviceLocalIds so we don't clobber other devices
        ProfileInfo merged = it->second;
        if (!profile.displayName.empty()) merged.displayName = profile.displayName;
        for (const auto& [devId, locId] : profile.deviceLocalIds) {
            merged.deviceLocalIds[devId] = locId;
        }
        reg.profiles[key] = merged;
        UploadString(prov, Paths::ProfileMeta(merged.system, merged.profileId),
                     Format::SerializeProfileInfo(merged));
    } else {
        reg.profiles[key] = profile;
        UploadString(prov, Paths::ProfileMeta(profile.system, profile.profileId),
                     Format::SerializeProfileInfo(profile));
    }

    return SaveRegistry(prov, reg);
}

bool SyncEngine::UpsertCatalogEntry(ICloudProvider* prov, const GameCatalogEntry& entry) {
    if (!prov || !prov->IsAuthenticated()) return false;
    if (entry.system.empty() || entry.profile.empty() || entry.gameId.empty()) return false;

    Registry reg;
    LoadRegistry(prov, reg); // ok if not yet created
    std::string key = entry.system + "/" + entry.profile + "/" + entry.gameId;
    reg.games[key] = entry;
    reg.updatedAt = NowUnix();
    return SaveRegistry(prov, reg);
}

bool SyncEngine::ListCatalogGames(ICloudProvider* prov,
                                  std::vector<GameCatalogEntry>& out,
                                  bool forceRescan) {
    out.clear();
    if (!prov || !prov->IsAuthenticated()) return false;

    Registry reg;
    bool hasReg = LoadRegistry(prov, reg);
    if (hasReg && !forceRescan && !reg.games.empty()) {
        out.reserve(reg.games.size());
        for (const auto& [_, entry] : reg.games) {
            out.push_back(entry);
        }
        return true;
    }

    // Fallback: scan systems/<system>/<profile>/<gameId> and auto-populate registry.json
    std::map<std::string, GameCatalogEntry> scanned;
    auto systems = prov->ListSubfolders("systems/");
    for (const auto& sys : systems) {
        auto profiles = prov->ListSubfolders("systems/" + sys + "/");
        for (const auto& prof : profiles) {
            auto gameIds = prov->ListSubfolders("systems/" + sys + "/" + prof + "/");
            for (const auto& gid : gameIds) {
                if (gid == "activity") continue;
                GameCatalogEntry entry;
                entry.system = sys;
                entry.profile = prof;
                entry.gameId = gid;
                V4GameState st;
                if (FetchGameState(prov, {sys, prof, gid}, st)) {
                    entry.cn = st.cn;
                    entry.updatedAt = st.updatedAt;
                    entry.deviceName = st.deviceName;
                    entry.platform = st.platform;
                    entry.title = st.title;
                    entry.fileCount = static_cast<uint32_t>(st.files.size());
                }
                scanned[sys + "/" + prof + "/" + gid] = entry;
                out.push_back(std::move(entry));
            }
        }
    }

    if (!scanned.empty()) {
        reg.games = std::move(scanned);
        reg.updatedAt = NowUnix();
        SaveRegistry(prov, reg); // best-effort cache in registry.json for future 1-GET loads
    }
    return true;
}

std::string SyncEngine::ResolveLocalProfile(const Registry& reg,
                                            const std::string& system,
                                            const std::string& deviceId,
                                            const std::string& localProfileId) {
    if (system == "steam") {
        // Steam accountId is globally identical across all devices
        return localProfileId;
    }
    for (const auto& [_, p] : reg.profiles) {
        if (p.system != system) continue;
        auto dit = p.deviceLocalIds.find(deviceId);
        if (dit != p.deviceLocalIds.end() && dit->second == localProfileId) {
            return p.profileId;
        }
    }
    return {};
}

// ============================================================================
// Profile Limbo (unmapped emulator profiles)
// ============================================================================

bool SyncEngine::StagePendingProfileSave(const std::string& localV4Root,
                                         const std::string& system,
                                         const std::string& localProfileId,
                                         const std::string& gameId,
                                         const std::string& sourceSaveDir) {
    if (localV4Root.empty() || system.empty() || localProfileId.empty() || gameId.empty())
        return false;

    fs::path srcRoot = FileUtil::Utf8ToPath(sourceSaveDir);
    std::error_code ec;
    if (!fs::exists(srcRoot, ec) || !fs::is_directory(srcRoot, ec)) return false;

    fs::path dstRoot = FileUtil::Utf8ToPath(
        Paths::PendingProfileGameDir(localV4Root, system, localProfileId, gameId));
    fs::create_directories(dstRoot, ec);
    if (ec) return false;

    for (auto it = fs::recursive_directory_iterator(srcRoot, ec);
         !ec && it != fs::recursive_directory_iterator(); it.increment(ec)) {
        if (!it->is_regular_file(ec) || ec) continue;
        fs::path relPath = fs::relative(it->path(), srcRoot, ec);
        if (ec) continue;
        std::string relUtf8 = FileUtil::PathToUtf8(relPath);
        FileUtil::NormalizeSlashesInPlace(relUtf8);
        if (!Paths::IsSafeRelativePath(relUtf8)) continue;

        std::vector<uint8_t> bytes;
        if (!ReadLocalFileBytes(it->path(), bytes)) return false;
        if (!WriteLocalFileAtomic(dstRoot / relPath, bytes.data(), bytes.size())) return false;
    }
    return !ec;
}

std::vector<PendingProfileEntry> SyncEngine::ListPendingProfiles(const std::string& localV4Root) {
    std::vector<PendingProfileEntry> out;
    std::string base = localV4Root;
    if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
    fs::path pendingRoot = FileUtil::Utf8ToPath(base + "pending_profiles");

    std::error_code ec;
    if (!fs::exists(pendingRoot, ec) || !fs::is_directory(pendingRoot, ec)) return out;

    for (const auto& sysEntry : fs::directory_iterator(pendingRoot, ec)) {
        if (!sysEntry.is_directory(ec)) continue;
        std::string sysName = FileUtil::PathToUtf8(sysEntry.path().filename());
        for (const auto& profEntry : fs::directory_iterator(sysEntry.path(), ec)) {
            if (!profEntry.is_directory(ec)) continue;
            PendingProfileEntry item;
            item.system = sysName;
            item.localProfileId = FileUtil::PathToUtf8(profEntry.path().filename());
            for (const auto& gameEntry : fs::directory_iterator(profEntry.path(), ec)) {
                if (!gameEntry.is_directory(ec)) continue;
                item.gameIds.push_back(FileUtil::PathToUtf8(gameEntry.path().filename()));
            }
            if (!item.gameIds.empty()) {
                item.updatedAt = NowUnix();
                out.push_back(std::move(item));
            }
        }
    }
    return out;
}

bool SyncEngine::AssignPendingProfile(ICloudProvider* prov,
                                      const std::string& localV4Root,
                                      const std::string& system,
                                      const std::string& localProfileId,
                                      const std::string& cloudProfileId,
                                      const std::string& displayName,
                                      const PushOptions& opts,
                                      int* outFlushedGames) {
    if (outFlushedGames) *outFlushedGames = 0;
    if (!prov || !prov->IsAuthenticated()) return false;
    if (system.empty() || localProfileId.empty() || cloudProfileId.empty()) return false;

    ProfileInfo prof;
    prof.system = system;
    prof.profileId = cloudProfileId;
    prof.displayName = displayName.empty() ? cloudProfileId : displayName;
    prof.deviceLocalIds[opts.device.deviceId] = localProfileId;

    if (!UpsertProfile(prov, prof, opts.device)) return false;

    fs::path limboProfDir = FileUtil::Utf8ToPath(
        Paths::PendingProfileRoot(localV4Root, system, localProfileId));
    std::error_code ec;
    if (!fs::exists(limboProfDir, ec) || !fs::is_directory(limboProfDir, ec)) {
        return true; // mapping saved; nothing staged in limbo
    }

    int flushed = 0;
    bool allOk = true;
    for (const auto& gameEntry : fs::directory_iterator(limboProfDir, ec)) {
        if (!gameEntry.is_directory(ec)) continue;
        std::string gameId = FileUtil::PathToUtf8(gameEntry.path().filename());
        GameKey key{system, cloudProfileId, gameId};
        PushResult pr = PushGame(prov, key, FileUtil::PathToUtf8(gameEntry.path()), localV4Root, opts);
        if (pr.ok) {
            ++flushed;
            fs::remove_all(gameEntry.path(), ec);
        } else {
            allOk = false;
        }
    }

    if (allOk) {
        fs::remove_all(limboProfDir, ec);
    }
    if (outFlushedGames) *outFlushedGames = flushed;
    return allOk;
}

// ============================================================================
// Game state & Git-style Snapshots (Pull / Push / Rollback / Pin / Retention GC)
// ============================================================================

bool SyncEngine::FetchGameState(ICloudProvider* prov, const GameKey& key, V4GameState& out) {
    if (!prov || !prov->IsAuthenticated() || !key.valid()) return false;
    std::string text;
    if (!DownloadString(prov, Paths::GameState(key), text)) return false;
    return Format::DeserializeGameState(text, out);
}

bool SyncEngine::FetchSnapshot(ICloudProvider* prov, const GameKey& key, uint64_t cn, Snapshot& out) {
    if (!prov || !prov->IsAuthenticated() || !key.valid() || cn == 0) return false;
    std::string text;
    if (!DownloadString(prov, Paths::SnapshotFile(key, cn), text)) return false;
    return Format::DeserializeSnapshot(text, out);
}

bool SyncEngine::DownloadGameFile(ICloudProvider* prov,
                                  const GameKey& key,
                                  const BlobFileEntry& entry,
                                  std::vector<uint8_t>& out) {
    if (!prov || !prov->IsAuthenticated() || !key.valid() || entry.sha256.empty()) return false;
    std::vector<uint8_t> blobData;
    bool compressed = entry.compressed;
    if (!prov->Download(Paths::BlobFile(key, entry.sha256, compressed), blobData)) {
        compressed = !compressed;
        if (!prov->Download(Paths::BlobFile(key, entry.sha256, compressed), blobData)) {
            return false;
        }
    }
    if (compressed) {
        if (!Format::DecompressBlob(blobData, entry.size, out)) return false;
    } else {
        out = std::move(blobData);
    }
    if (Format::Sha256Bytes(out) != entry.sha256) {
        out.clear();
        return false;
    }
    return true;
}

static void CreateLocalPrePullBackup(const std::string& localV4Root,
                                     const GameKey& key,
                                     const fs::path& saveRoot,
                                     size_t maxBackups = 3) {
    if (localV4Root.empty() || maxBackups == 0) return;
    std::error_code ec;
    if (!fs::exists(saveRoot, ec) || !fs::is_directory(saveRoot, ec)) return;

    // Check if saveRoot has at least one regular file to back up
    bool hasFiles = false;
    for (auto it = fs::recursive_directory_iterator(saveRoot, ec);
         !ec && it != fs::recursive_directory_iterator(); it.increment(ec)) {
        if (it->is_regular_file(ec) && !ec) {
            hasFiles = true;
            break;
        }
    }
    if (!hasFiles) return;

    std::string base = localV4Root;
    if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
    fs::path backupParent = FileUtil::Utf8ToPath(
        base + "backups/" + key.system + "/" + key.profile + "/" + key.gameId);
    fs::create_directories(backupParent, ec);
    if (ec) return;

    static std::atomic<uint32_t> s_backupSeq{0};
    char stampBuf[64];
    std::snprintf(stampBuf, sizeof(stampBuf), "%012llu_%04u",
                  static_cast<unsigned long long>(NowUnix()),
                  static_cast<unsigned>(++s_backupSeq % 10000));
    fs::path backupDir = backupParent / stampBuf;
    fs::create_directories(backupDir, ec);
    if (ec) return;

    for (auto it = fs::recursive_directory_iterator(saveRoot, ec);
         !ec && it != fs::recursive_directory_iterator(); it.increment(ec)) {
        if (!it->is_regular_file(ec) || ec) continue;
        fs::path rel = fs::relative(it->path(), saveRoot, ec);
        if (ec) continue;
        std::string relUtf8 = FileUtil::PathToUtf8(rel);
        FileUtil::NormalizeSlashesInPlace(relUtf8);
        if (relUtf8.rfind(".cr_staging", 0) == 0) continue;
        fs::path dst = backupDir / rel;
        fs::create_directories(dst.parent_path(), ec);
        fs::copy_file(it->path(), dst, fs::copy_options::overwrite_existing, ec);
    }

    // Rotate backups: keep only the newest maxBackups directories
    std::vector<fs::path> dirs;
    for (const auto& entry : fs::directory_iterator(backupParent, ec)) {
        if (entry.is_directory(ec)) dirs.push_back(entry.path());
    }
    if (dirs.size() > maxBackups) {
        std::sort(dirs.begin(), dirs.end());
        size_t toRemove = dirs.size() - maxBackups;
        for (size_t i = 0; i < toRemove; ++i) {
            fs::remove_all(dirs[i], ec);
        }
    }
}

static bool PromoteStagedFile(const fs::path& stagedPath, const fs::path& targetPath) {
    std::error_code ec;
    if (targetPath.has_parent_path()) {
        fs::create_directories(targetPath.parent_path(), ec);
        if (ec) return false;
    }
#ifdef _WIN32
    // Replace existing file atomically when on same volume; fallback to atomic copy across volumes
    if (MoveFileExW(stagedPath.c_str(), targetPath.c_str(),
                    MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        return true;
    }
#else
    fs::rename(stagedPath, targetPath, ec);
    if (!ec) return true;
#endif
    std::vector<uint8_t> bytes;
    if (!ReadLocalFileBytes(stagedPath, bytes)) return false;
    if (!WriteLocalFileAtomic(targetPath, bytes.data(), bytes.size())) return false;
    fs::remove(stagedPath, ec);
    return true;
}

static fs::path MakeStagingDir(const std::string& localV4Root,
                               const GameKey& key,
                               const fs::path& saveRoot) {
    static std::atomic<uint32_t> s_stageSeq{0};
    std::string suffix = std::to_string(NowUnix()) + "_" + std::to_string(++s_stageSeq);
    if (!localV4Root.empty()) {
        std::string base = localV4Root;
        if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
        return FileUtil::Utf8ToPath(
            base + "staging/" + key.system + "/" + key.profile + "/" + key.gameId + "_" + suffix);
    }
    return saveRoot / (".cr_staging_" + suffix);
}

PullResult SyncEngine::PullGame(ICloudProvider* prov,
                                const GameKey& key,
                                const std::string& localSaveDir,
                                const std::string& localV4Root) {
    PullResult res;
    if (!prov || !prov->IsAuthenticated() || !key.valid()) {
        res.error = "Invalid provider or game key";
        return res;
    }

    // 1 GET for HEAD state.json
    V4GameState cloudState;
    if (!FetchGameState(prov, key, cloudState)) {
        if (prov->HasAuthFailure()) {
            res.error = "Authentication expired: " + prov->LastAuthError();
        } else {
            auto st = prov->CheckExists(Paths::GameState(key));
            if (prov->HasAuthFailure()) {
                res.error = "Authentication expired: " + prov->LastAuthError();
            } else if (st == ICloudProvider::ExistsStatus::Error) {
                res.error = "Could not reach cloud provider (network or server error)";
            } else {
                res.error = "Cloud state not found";
            }
        }
        return res;
    }
    res.cloudCn = cloudState.cn;

    fs::path saveRoot = FileUtil::Utf8ToPath(localSaveDir);
    std::error_code ec;
    fs::create_directories(saveRoot, ec);
    if (ec) {
        res.error = "Cannot create local save dir";
        return res;
    }

    // Phase 1: Incremental SHA-256 diff -> identify changed blobs (size pre-check avoids hashing obvious mismatches)
    fs::path stagingDir = MakeStagingDir(localV4Root, key, saveRoot);
    std::vector<std::pair<fs::path, fs::path>> stagedToPromote; // (stagedPath, targetPath)
    auto cleanupStaging = [&]() {
        std::error_code cec;
        if (fs::exists(stagingDir, cec)) fs::remove_all(stagingDir, cec);
    };

    struct DownloadTask {
        std::string relPath;
        BlobFileEntry entry;
        fs::path targetPath;
        fs::path stagedPath;
    };
    std::vector<DownloadTask> tasks;
    for (const auto& [relPath, entry] : cloudState.files) {
        if (!Paths::IsSafeRelativePath(relPath)) continue;
        fs::path targetPath = saveRoot / FileUtil::Utf8ToPath(relPath);

        std::error_code szEc;
        uint64_t existingSize = fs::file_size(targetPath, szEc);
        if (!szEc && existingSize == entry.size) {
            std::vector<uint8_t> existing;
            if (ReadLocalFileBytes(targetPath, existing) &&
                Format::Sha256Bytes(existing) == entry.sha256) {
                ++res.skippedUnchanged;
                continue;
            }
        }
        tasks.push_back({relPath, entry, targetPath, stagingDir / FileUtil::Utf8ToPath(relPath)});
    }

    if (!tasks.empty()) {
        std::atomic<size_t> nextIdx{0};
        std::atomic<bool> failed{false};
        std::mutex errMtx;
        std::string firstError;

        auto worker = [&]() {
            for (;;) {
                if (failed.load(std::memory_order_acquire)) return;
                size_t idx = nextIdx.fetch_add(1, std::memory_order_relaxed);
                if (idx >= tasks.size()) return;
                const auto& t = tasks[idx];

                std::vector<uint8_t> blobData;
                if (!DownloadGameFile(prov, key, t.entry, blobData)) {
                    failed.store(true, std::memory_order_release);
                    std::lock_guard<std::mutex> lk(errMtx);
                    if (firstError.empty()) firstError = "Failed to download or verify blob for " + t.relPath;
                    return;
                }
                if (!WriteLocalFileAtomic(t.stagedPath, blobData.data(), blobData.size())) {
                    failed.store(true, std::memory_order_release);
                    std::lock_guard<std::mutex> lk(errMtx);
                    if (firstError.empty()) firstError = "Failed to stage local file " + t.relPath;
                    return;
                }
            }
        };

        size_t numWorkers = std::min<size_t>(4, tasks.size());
        if (numWorkers <= 1) {
            worker();
        } else {
            std::vector<std::thread> pool;
            pool.reserve(numWorkers);
            for (size_t i = 0; i < numWorkers; ++i) pool.emplace_back(worker);
            for (auto& th : pool) th.join();
        }

        if (failed.load(std::memory_order_acquire)) {
            cleanupStaging();
            if (prov->HasAuthFailure()) {
                res.error = "Authentication expired: " + prov->LastAuthError();
            } else {
                res.error = firstError.empty() ? "Failed to download one or more blobs" : firstError;
            }
            return res;
        }
        stagedToPromote.reserve(tasks.size());
        for (auto& t : tasks) {
            stagedToPromote.emplace_back(std::move(t.stagedPath), std::move(t.targetPath));
        }
    }

    // Phase 2: All blobs 100% downloaded & verified -> back up existing local saves, then promote atomically
    if (!stagedToPromote.empty()) {
        CreateLocalPrePullBackup(localV4Root, key, saveRoot, 3);
        for (const auto& [stagedPath, targetPath] : stagedToPromote) {
            if (!PromoteStagedFile(stagedPath, targetPath)) {
                cleanupStaging();
                res.error = "Failed to promote staged file to " + FileUtil::PathToUtf8(targetPath);
                return res;
            }
            ++res.downloadedBlobs;
        }
    }
    cleanupStaging();

    // Persist local copy of state.json
    if (!localV4Root.empty()) {
        WriteLocalStringAtomic(FileUtil::Utf8ToPath(LocalGameMetaPath(localV4Root, key, "state.json")),
                               Format::SerializeGameState(cloudState));
    }

    res.hadNewer = (res.downloadedBlobs > 0);
    res.ok = true;
    return res;
}

static std::string LocalSnapshotCachePath(const std::string& localV4Root, const GameKey& key, uint64_t cn) {
    if (localV4Root.empty()) return {};
    std::string base = localV4Root;
    if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
    return base + Paths::SnapshotFile(key, cn);
}

static bool LoadLocalCachedSnapshot(const std::string& localV4Root,
                                    const GameKey& key,
                                    uint64_t cn,
                                    Snapshot& out) {
    std::string cachePath = LocalSnapshotCachePath(localV4Root, key, cn);
    if (cachePath.empty()) return false;
    std::vector<uint8_t> raw;
    if (!ReadLocalFileBytes(FileUtil::Utf8ToPath(cachePath), raw)) return false;
    std::string text(raw.begin(), raw.end());
    return Format::DeserializeSnapshot(text, out);
}

static void SaveLocalCachedSnapshot(const std::string& localV4Root,
                                    const GameKey& key,
                                    uint64_t cn,
                                    const std::string& serialized) {
    std::string cachePath = LocalSnapshotCachePath(localV4Root, key, cn);
    if (cachePath.empty()) return;
    WriteLocalStringAtomic(FileUtil::Utf8ToPath(cachePath), serialized);
}

static int RunRetentionGC(ICloudProvider* prov,
                          const GameKey& key,
                          const V4GameState& headState,
                          const std::string& localV4Root,
                          size_t retentionCount) {
    if (retentionCount == 0) return 0;

    // 1. List snapshots/*.json
    std::vector<ICloudProvider::FileInfo> snapFiles;
    bool complete = false;
    if (!prov->ListChecked(Paths::SnapshotsPrefix(key), snapFiles, &complete) || !complete) {
        return 0;
    }

    // Parse snapshot CNs
    struct SnapItem {
        uint64_t cn = 0;
        std::string path;
    };
    std::vector<SnapItem> items;
    for (const auto& fi : snapFiles) {
        auto slash = fi.path.rfind('/');
        std::string name = (slash == std::string::npos) ? fi.path : fi.path.substr(slash + 1);
        if (name.size() <= 5 || name.substr(name.size() - 5) != ".json") continue;
        std::string stem = name.substr(0, name.size() - 5);
        if (!IsAllDigits(stem)) continue;
        try {
            items.push_back({std::stoull(stem), fi.path});
        } catch (...) {
            continue;
        }
    }

    if (items.size() <= retentionCount) return 0;

    // Sort newest first
    std::sort(items.begin(), items.end(), [](const SnapItem& a, const SnapItem& b) {
        return a.cn > b.cn;
    });

    // Fast lookup of authoritative pinned flags already embedded in HEAD state.json.
    std::unordered_map<uint64_t, bool> recentPinned;
    for (const auto& rs : headState.recentSnapshots) {
        recentPinned[rs.cn] = rs.pinned;
    }

    // Collect referenced blob SHAs from HEAD + kept snapshots + pinned snapshots.
    // Snapshot file lists are immutable per CN, so retained snapshots are served
    // from the local snapshot cache (0 cloud GETs). Only candidates beyond the
    // unpinned retention window check cloud pinned status before deletion.
    std::unordered_set<std::string> keepShas;
    for (const auto& [_, f] : headState.files) keepShas.insert(f.sha256);

    std::vector<SnapItem> snapsToDelete;
    size_t unpinnedKept = 0;
    for (const auto& item : items) {
        Snapshot snap;
        bool loadedLocally = LoadLocalCachedSnapshot(localV4Root, key, item.cn, snap);
        auto rpIt = recentPinned.find(item.cn);
        bool knownPinned = (rpIt != recentPinned.end()) ? rpIt->second : (loadedLocally && snap.pinned);

        if (loadedLocally && (knownPinned || unpinnedKept < retentionCount)) {
            if (!knownPinned) ++unpinnedKept;
            for (const auto& [_, f] : snap.files) keepShas.insert(f.sha256);
            continue;
        }

        // Cache miss OR deletion candidate: verify authoritative snapshot remotely
        // so a remote PinSnapshot from another device is never accidentally pruned.
        std::string snapText;
        if (!DownloadString(prov, Paths::SnapshotFile(key, item.cn), snapText) ||
            !Format::DeserializeSnapshot(snapText, snap)) {
            // Conservative: abort GC rather than risk deleting live blobs.
            return 0;
        }
        SaveLocalCachedSnapshot(localV4Root, key, item.cn, snapText);

        bool keep = snap.pinned || (unpinnedKept < retentionCount);
        if (keep) {
            if (!snap.pinned) ++unpinnedKept;
            for (const auto& [_, f] : snap.files) keepShas.insert(f.sha256);
        } else {
            snapsToDelete.push_back(item);
        }
    }

    if (snapsToDelete.empty()) return 0;

    // List flat blobs/ and delete only unreferenced blobs
    std::vector<ICloudProvider::FileInfo> blobFiles;
    bool blobsComplete = false;
    if (!prov->ListChecked(Paths::BlobsPrefix(key), blobFiles, &blobsComplete) || !blobsComplete) {
        return 0;
    }

    int deletedBlobs = 0;
    for (const auto& bf : blobFiles) {
        auto slash = bf.path.rfind('/');
        std::string leaf = (slash == std::string::npos) ? bf.path : bf.path.substr(slash + 1);
        std::string sha = leaf;
        if (sha.size() > 2 && sha.substr(sha.size() - 2) == ".z") {
            sha = sha.substr(0, sha.size() - 2);
        }
        if (sha.size() != 64) continue;
        if (keepShas.count(sha) == 0) {
            if (prov->Remove(bf.path)) ++deletedBlobs;
        }
    }

    for (const auto& sp : snapsToDelete) {
        prov->Remove(sp.path);
        std::string localSnap = LocalSnapshotCachePath(localV4Root, key, sp.cn);
        if (!localSnap.empty()) {
            std::error_code rmEc;
            fs::remove(FileUtil::Utf8ToPath(localSnap), rmEc);
        }
    }
    return deletedBlobs;
}

PushResult SyncEngine::PushGame(ICloudProvider* prov,
                                const GameKey& key,
                                const std::string& localSaveDir,
                                const std::string& localV4Root,
                                const PushOptions& opts) {
    PushResult res;
    if (!prov || !prov->IsAuthenticated() || !key.valid()) {
        res.error = "Invalid provider or game key";
        return res;
    }

    fs::path saveRoot = FileUtil::Utf8ToPath(localSaveDir);
    std::error_code ec;
    if (!fs::exists(saveRoot, ec) || !fs::is_directory(saveRoot, ec)) {
        res.error = "Local save directory does not exist";
        return res;
    }

    // 1. Fetch existing cloud HEAD (if any)
    V4GameState prevState;
    bool hasPrev = FetchGameState(prov, key, prevState);
    if (!hasPrev && prov->HasAuthFailure()) {
        res.error = "Authentication expired: " + prov->LastAuthError();
        return res;
    }

    // 2. Build known SHAs from previous HEAD so unchanged files don't stay buffered in RAM.
    std::unordered_map<std::string, BlobFileEntry> knownShas;
    if (hasPrev) {
        for (const auto& [_, pe] : prevState.files) {
            knownShas[pe.sha256] = pe;
        }
    }

    // Scan local directory & hash every safe file (keep raw bytes only for new blobs)
    struct LocalFileData {
        BlobFileEntry entry;
        std::vector<uint8_t> raw;
    };
    std::map<std::string, LocalFileData> localFiles;
    std::unordered_set<std::string> seenNewShas;
    uint64_t nowTs = NowUnix();

    for (auto it = fs::recursive_directory_iterator(saveRoot, ec);
         !ec && it != fs::recursive_directory_iterator(); it.increment(ec)) {
        if (!it->is_regular_file(ec) || ec) continue;
        fs::path relPath = fs::relative(it->path(), saveRoot, ec);
        if (ec) continue;
        std::string relUtf8 = FileUtil::PathToUtf8(relPath);
        FileUtil::NormalizeSlashesInPlace(relUtf8);
        if (!Paths::IsSafeRelativePath(relUtf8)) continue;
        // Skip CloudRedirect internal metadata/staging files so v3 artifacts
        // in LocalStoragePath never pollute v4 snapshots.
        if (relUtf8.rfind(".cloudredirect/", 0) == 0 ||
            relUtf8.rfind(".cr_staging/", 0) == 0 ||
            (relUtf8.size() >= 14 && relUtf8.compare(relUtf8.size() - 14, 14, ".cloudredirect") == 0)) {
            continue;
        }

        std::vector<uint8_t> raw;
        if (!ReadLocalFileBytes(it->path(), raw)) {
            res.error = "Failed to read local file " + relUtf8;
            return res;
        }

        LocalFileData lf;
        lf.entry.sha256 = Format::Sha256Bytes(raw);
        lf.entry.sha1 = Sha1HexBytes(raw);
        lf.entry.size = raw.size();
        lf.entry.storedSize = raw.size();
        lf.entry.compressed = false;
        lf.entry.timestamp = nowTs;
        if (knownShas.find(lf.entry.sha256) == knownShas.end() &&
            seenNewShas.insert(lf.entry.sha256).second) {
            lf.raw = std::move(raw);
        }
        localFiles[relUtf8] = std::move(lf);
    }

    // 3. Anti-corruption guardrails (unless explicitly bypassed)
    if (hasPrev && !opts.forceBypassGuardrails) {
        // Guardrail A: mass deletion (>50% of previous files vanished when >=2 files existed)
        if (prevState.files.size() >= 2 && localFiles.size() * 2 < prevState.files.size()) {
            res.guardrailTriggered = true;
            res.guardrailReason = "Guardrail: local save directory lost more than 50% of files (" +
                                  std::to_string(localFiles.size()) + " vs " +
                                  std::to_string(prevState.files.size()) + " on cloud)";
            res.error = res.guardrailReason;
            return res;
        }
        // Guardrail B: overwriting a previously non-empty file with 0 bytes
        for (const auto& [rel, prevEntry] : prevState.files) {
            auto lit = localFiles.find(rel);
            if (lit != localFiles.end() && prevEntry.size > 0 && lit->second.entry.size == 0) {
                res.guardrailTriggered = true;
                res.guardrailReason = "Guardrail: refusing to overwrite non-empty cloud save '" +
                                      rel + "' with 0-byte file";
                res.error = res.guardrailReason;
                return res;
            }
        }
    }

    // 4. Deduplicate against previous HEAD SHAs and upload missing flat blobs
    std::vector<ICloudProvider::UploadItem> batch;
    std::unordered_set<std::string> queuedShas;
    for (auto& [rel, lf] : localFiles) {
        auto kit = knownShas.find(lf.entry.sha256);
        if (kit != knownShas.end()) {
            // Blob already durable on cloud!
            lf.entry.compressed = kit->second.compressed;
            lf.entry.storedSize = kit->second.storedSize;
            ++res.reusedBlobs;
            continue;
        }
        if (queuedShas.count(lf.entry.sha256) > 0) {
            // Same content as another file in this same push
            ++res.reusedBlobs;
            continue;
        }

        std::vector<uint8_t> payload;
        if (opts.enableCompression && Format::TryCompressBlob(lf.raw, payload)) {
            lf.entry.compressed = true;
            lf.entry.storedSize = payload.size();
            lf.raw.clear();
            lf.raw.shrink_to_fit();
        } else {
            lf.entry.compressed = false;
            lf.entry.storedSize = lf.raw.size();
            payload = std::move(lf.raw);
        }

        ICloudProvider::UploadItem item;
        item.path = Paths::BlobFile(key, lf.entry.sha256, lf.entry.compressed);
        item.data = std::move(payload);
        batch.push_back(std::move(item));
        queuedShas.insert(lf.entry.sha256);
    }

    // Propagate compressed/storedSize for duplicate SHAs within this push
    std::unordered_map<std::string, std::pair<bool, uint64_t>> batchMeta;
    for (const auto& [_, lf] : localFiles) {
        if (batchMeta.find(lf.entry.sha256) == batchMeta.end()) {
            batchMeta[lf.entry.sha256] = {lf.entry.compressed, lf.entry.storedSize};
        }
    }
    for (auto& [_, lf] : localFiles) {
        auto it = batchMeta.find(lf.entry.sha256);
        if (it != batchMeta.end()) {
            lf.entry.compressed = it->second.first;
            lf.entry.storedSize = it->second.second;
        }
    }

    if (!batch.empty()) {
        if (!prov->UploadBatch(batch)) {
            res.error = prov->HasAuthFailure()
                ? ("Authentication expired: " + prov->LastAuthError())
                : "Failed to upload one or more blobs";
            return res;
        }
        res.uploadedBlobs = static_cast<int>(batch.size());
    }

    // 5. Build immutable Snapshot (CN = prev.cn + 1)
    uint64_t newCn = hasPrev ? (prevState.cn + 1) : 1;
    Snapshot snap;
    snap.cn = newCn;
    snap.parentCn = hasPrev ? prevState.cn : 0;
    snap.timestamp = nowTs;
    snap.deviceId = opts.device.deviceId;
    snap.deviceName = opts.device.deviceName;
    snap.platform = opts.device.platform;
    snap.source = opts.source;
    snap.pinned = opts.pinned;
    snap.note = opts.note;
    for (const auto& [rel, lf] : localFiles) {
        snap.files[rel] = lf.entry;
    }

    const std::string snapJson = Format::SerializeSnapshot(snap);
    if (!UploadString(prov, Paths::SnapshotFile(key, newCn), snapJson)) {
        res.error = prov->HasAuthFailure()
            ? ("Authentication expired: " + prov->LastAuthError())
            : ("Failed to upload snapshot " + std::to_string(newCn));
        return res;
    }
    SaveLocalCachedSnapshot(localV4Root, key, newCn, snapJson);

    // 6. Update HEAD state.json
    V4GameState newState = hasPrev ? prevState : V4GameState{};
    newState.schemaVersion = kCurrentFormatVersion;
    newState.cn = newCn;
    newState.parentCn = snap.parentCn;
    newState.updatedAt = nowTs;
    newState.deviceId = opts.device.deviceId;
    newState.deviceName = opts.device.deviceName;
    newState.platform = opts.device.platform;
    newState.source = opts.source;
    if (!opts.gameTitle.empty()) newState.title = opts.gameTitle;
    newState.files = snap.files;

    // Prepend summary to recentSnapshots (keep latest kRecentSnapshotsInHead)
    newState.recentSnapshots.insert(newState.recentSnapshots.begin(), snap.ToSummary());
    if (newState.recentSnapshots.size() > kRecentSnapshotsInHead) {
        newState.recentSnapshots.resize(kRecentSnapshotsInHead);
    }

    if (!UploadString(prov, Paths::GameState(key), Format::SerializeGameState(newState))) {
        res.error = prov->HasAuthFailure()
            ? ("Authentication expired: " + prov->LastAuthError())
            : "Failed to upload state.json";
        return res;
    }

    if (!newState.title.empty() && (!hasPrev || prevState.title != newState.title)) {
        UploadString(prov, Paths::GameMeta(key), Format::SerializeGameMeta(key, newState.title, nowTs));
    }

    // Save local state.json
    if (!localV4Root.empty()) {
        WriteLocalStringAtomic(FileUtil::Utf8ToPath(LocalGameMetaPath(localV4Root, key, "state.json")),
                               Format::SerializeGameState(newState));
    }

    // 7. Update catalog summary in registry.json (best-effort, enables 1-GET library loads)
    GameCatalogEntry catEntry;
    catEntry.system = key.system;
    catEntry.profile = key.profile;
    catEntry.gameId = key.gameId;
    catEntry.title = newState.title;
    catEntry.cn = newState.cn;
    catEntry.updatedAt = newState.updatedAt;
    catEntry.deviceName = newState.deviceName;
    catEntry.platform = newState.platform;
    catEntry.fileCount = static_cast<uint32_t>(newState.files.size());
    UpsertCatalogEntry(prov, catEntry);

    // 8. Retention-based GC (keeps last opts.retentionCount unpinned + all pinned snapshots)
    res.gcDeletedBlobs = RunRetentionGC(prov, key, newState, localV4Root, opts.retentionCount);

    res.newCn = newCn;
    res.ok = true;
    return res;
}

PushResult SyncEngine::RollbackGame(ICloudProvider* prov,
                                    const GameKey& key,
                                    uint64_t targetCn,
                                    const std::string& localSaveDir,
                                    const std::string& localV4Root,
                                    const PushOptions& opts) {
    PushResult res;
    if (!prov || !prov->IsAuthenticated() || !key.valid() || targetCn == 0) {
        res.error = "Invalid arguments for rollback";
        return res;
    }

    Snapshot targetSnap;
    if (!FetchSnapshot(prov, key, targetCn, targetSnap)) {
        res.error = "Target snapshot CN " + std::to_string(targetCn) + " not found";
        return res;
    }

    fs::path saveRoot = FileUtil::Utf8ToPath(localSaveDir);
    fs::path stagingDir = MakeStagingDir(localV4Root, key, saveRoot);
    std::vector<std::pair<fs::path, fs::path>> stagedToPromote;
    auto cleanupStaging = [&]() {
        std::error_code cec;
        if (fs::exists(stagingDir, cec)) fs::remove_all(stagingDir, cec);
    };

    // Phase 1: Stage and verify all blobs from targetSnap before modifying localSaveDir
    for (const auto& [relPath, entry] : targetSnap.files) {
        if (!Paths::IsSafeRelativePath(relPath)) continue;
        std::vector<uint8_t> blobData;
        if (!prov->Download(Paths::BlobFile(key, entry.sha256, entry.compressed), blobData)) {
            cleanupStaging();
            res.error = "Missing blob during rollback for " + relPath;
            return res;
        }
        if (entry.compressed) {
            std::vector<uint8_t> decomp;
            if (!Format::DecompressBlob(blobData, entry.size, decomp)) {
                cleanupStaging();
                res.error = "Decompression failed during rollback for " + relPath;
                return res;
            }
            blobData = std::move(decomp);
        }
        if (Format::Sha256Bytes(blobData) != entry.sha256) {
            cleanupStaging();
            res.error = "SHA-256 mismatch during rollback for " + relPath;
            return res;
        }
        fs::path stagedPath = stagingDir / FileUtil::Utf8ToPath(relPath);
        if (!WriteLocalFileAtomic(stagedPath, blobData.data(), blobData.size())) {
            cleanupStaging();
            res.error = "Failed to stage file during rollback: " + relPath;
            return res;
        }
        stagedToPromote.emplace_back(std::move(stagedPath), saveRoot / FileUtil::Utf8ToPath(relPath));
    }

    // Phase 2: Back up existing saves, replace saveRoot with staged files
    CreateLocalPrePullBackup(localV4Root, key, saveRoot, 3);
    std::error_code ec;
    fs::remove_all(saveRoot, ec);
    fs::create_directories(saveRoot, ec);
    if (ec) {
        cleanupStaging();
        res.error = "Failed to prepare local directory for rollback";
        return res;
    }
    for (const auto& [stagedPath, targetPath] : stagedToPromote) {
        if (!PromoteStagedFile(stagedPath, targetPath)) {
            cleanupStaging();
            res.error = "Failed to restore file " + FileUtil::PathToUtf8(targetPath);
            return res;
        }
    }
    cleanupStaging();

    // Publish as a new CN (non-destructive rollback!)
    PushOptions rbOpts = opts;
    rbOpts.forceBypassGuardrails = true;
    if (rbOpts.note.empty()) {
        rbOpts.note = "Rollback to CN " + std::to_string(targetCn);
    }
    return PushGame(prov, key, localSaveDir, localV4Root, rbOpts);
}

bool SyncEngine::PinSnapshot(ICloudProvider* prov,
                             const GameKey& key,
                             uint64_t targetCn,
                             bool pinned) {
    if (!prov || !prov->IsAuthenticated() || !key.valid() || targetCn == 0) return false;

    Snapshot snap;
    if (!FetchSnapshot(prov, key, targetCn, snap)) return false;
    snap.pinned = pinned;
    if (!UploadString(prov, Paths::SnapshotFile(key, targetCn), Format::SerializeSnapshot(snap))) {
        return false;
    }

    V4GameState state;
    if (FetchGameState(prov, key, state)) {
        for (auto& s : state.recentSnapshots) {
            if (s.cn == targetCn) s.pinned = pinned;
        }
        UploadString(prov, Paths::GameState(key), Format::SerializeGameState(state));
    }
    return true;
}

// ============================================================================
// Activity / Playtime session log (for charts & heatmaps)
// ============================================================================

bool SyncEngine::LoadActivityYear(ICloudProvider* prov,
                                  const std::string& system,
                                  const std::string& profileId,
                                  int year,
                                  std::vector<ActivitySession>& out) {
    out.clear();
    if (!prov || !prov->IsAuthenticated()) return false;
    std::string text;
    if (!DownloadString(prov, Paths::ActivityYear(system, profileId, year), text)) {
        return false;
    }
    return Format::DeserializeActivitySessions(text, out);
}

bool SyncEngine::RecordSession(ICloudProvider* prov,
                               const std::string& system,
                               const std::string& profileId,
                               const std::string& localV4Root,
                               const ActivitySession& session) {
    if (!prov || !prov->IsAuthenticated()) return false;
    if (system.empty() || profileId.empty() || session.gameId.empty()) return false;
    if (session.endTs < session.startTs) return false;

    int year = UnixToYear(session.startTs > 0 ? session.startTs : NowUnix());
    std::vector<ActivitySession> sessions;
    LoadActivityYear(prov, system, profileId, year, sessions);

    // Dedup by (gameId, startTs, deviceId)
    for (const auto& existing : sessions) {
        if (existing.gameId == session.gameId &&
            existing.startTs == session.startTs &&
            existing.deviceId == session.deviceId) {
            return true;
        }
    }
    sessions.push_back(session);

    std::string serialized = Format::SerializeActivitySessions(sessions);
    if (!localV4Root.empty()) {
        std::string base = localV4Root;
        if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
        WriteLocalStringAtomic(
            FileUtil::Utf8ToPath(base + Paths::ActivityYear(system, profileId, year)),
            serialized);
    }
    bool actOk = UploadString(prov, Paths::ActivityYear(system, profileId, year), serialized);

    // Also accrue minutes into profile stats.json (so PC Steam & Android Stats tab both see it)
    uint64_t mins = (session.endTs - session.startTs) / 60ULL;
    if (mins > 0) {
        Json::Value statsRoot = Json::Object();
        std::string statsStr;
        if (DownloadString(prov, Paths::ProfileStats(system, profileId), statsStr)) {
            Json::Value parsed = Json::Parse(statsStr);
            if (parsed.type == Json::Type::Object) statsRoot = std::move(parsed);
        }
        auto& appObj = statsRoot.objVal[session.gameId];
        if (appObj.type != Json::Type::Object) appObj = Json::Object();
        auto& pt = appObj.objVal["playtime"];
        if (pt.type != Json::Type::Object) pt = Json::Object();

        std::string platKey = (session.platform == "android") ? "android"
                            : (session.platform == "linux")   ? "linux"
                            : (session.platform == "mac")     ? "mac"
                                                              : "windows";
        std::string devKey = session.deviceId.empty() ? platKey : session.deviceId;
        auto& pd = pt.objVal["per_device"];
        if (pd.type != Json::Type::Object) pd = Json::Object();
        auto& devObj = pd.objVal[devKey];
        if (devObj.type != Json::Type::Object) devObj = Json::Object();

        uint64_t prevDevPlat = static_cast<uint64_t>(devObj[platKey].integer());
        devObj.objVal[platKey] = Json::Number(static_cast<double>(prevDevPlat + mins));

        auto& daysObj = devObj.objVal["days"];
        if (daysObj.type != Json::Type::Object) daysObj = Json::Object();
        std::string dayIdxStr = std::to_string(session.startTs / 86400ULL);
        uint64_t prevDay = static_cast<uint64_t>(daysObj[dayIdxStr].integer());
        daysObj.objVal[dayIdxStr] = Json::Number(static_cast<double>(prevDay + mins));

        uint64_t prevPlatTotal = static_cast<uint64_t>(pt[platKey].integer());
        uint64_t prevForever = static_cast<uint64_t>(pt["minutes_forever"].integer());
        uint64_t prevLast = static_cast<uint64_t>(pt["last_played"].integer());
        pt.objVal[platKey] = Json::Number(static_cast<double>(prevPlatTotal + mins));
        pt.objVal["minutes_forever"] = Json::Number(static_cast<double>(prevForever + mins));
        if (session.endTs > prevLast) {
            pt.objVal["last_played"] = Json::Number(static_cast<double>(session.endTs));
        }
        UploadString(prov, Paths::ProfileStats(system, profileId), Json::Stringify(statsRoot));
    }
    return actOk;
}

bool SyncEngine::MergeGseAchievements(ICloudProvider* prov,
                                      const GameKey& key,
                                      const std::string& gseJsonContent,
                                      int* outNewlyUnlocked) {
    if (outNewlyUnlocked) *outNewlyUnlocked = 0;
    if (!prov || !prov->IsAuthenticated() || !key.valid()) return false;

    Json::Value gse = Json::Parse(gseJsonContent);
    if (gse.type != Json::Type::Object) return false;

    Json::Value statsRoot = Json::Object();
    std::string existingStr;
    if (DownloadString(prov, Paths::ProfileStats(key.system, key.profile), existingStr)) {
        Json::Value parsed = Json::Parse(existingStr);
        if (parsed.type == Json::Type::Object) statsRoot = std::move(parsed);
    }

    auto& appObj = statsRoot.objVal[key.gameId];
    if (appObj.type != Json::Type::Object) appObj = Json::Object();
    auto& gseMap = appObj.objVal["gse_achievements"];
    if (gseMap.type != Json::Type::Object) gseMap = Json::Object();

    int newlyUnlocked = 0;
    bool changed = false;

    for (const auto& [achName, achVal] : gse.objVal) {
        if (achName.empty() || achVal.type != Json::Type::Object) continue;
        bool earned = achVal["earned"].boolean();
        if (!earned) continue;
        uint64_t earnedTs = static_cast<uint64_t>(achVal["earned_time"].integer());
        if (earnedTs == 0) earnedTs = NowUnix();

        // 1. Merge into gse_achievements map (BitwiseOr semantics: once earned, stays earned)
        auto it = gseMap.objVal.find(achName);
        if (it == gseMap.objVal.end() || !it->second["earned"].boolean()) {
            Json::Value entry = Json::Object();
            Json::Value tBool; tBool.type = Json::Type::Bool; tBool.boolVal = true;
            entry.objVal["earned"] = tBool;
            entry.objVal["earned_time"] = Json::Number(static_cast<double>(earnedTs));
            gseMap.objVal[achName] = std::move(entry);
            ++newlyUnlocked;
            changed = true;
        }

        // 2. Also BitwiseOr into Steam achievement blocks if a matching name exists
        auto& achArr = appObj.objVal["achievements"];
        if (achArr.type == Json::Type::Array) {
            for (auto& blk : achArr.arrVal) {
                if (blk.type != Json::Type::Object) continue;
                auto& names = blk.objVal["names"];
                if (names.type != Json::Type::Array) continue;
                for (size_t b = 0; b < names.arrVal.size() && b < 32; ++b) {
                    if (names.arrVal[b].str() == achName) {
                        uint32_t bits = static_cast<uint32_t>(blk["bits"].integer());
                        uint32_t mask = (1u << b);
                        if ((bits & mask) == 0) {
                            blk.objVal["bits"] = Json::Number(static_cast<double>(bits | mask));
                            auto& times = blk.objVal["unlock_times"];
                            if (times.type == Json::Type::Array && b < times.arrVal.size()) {
                                times.arrVal[b] = Json::Number(static_cast<double>(earnedTs));
                            }
                            changed = true;
                        }
                    }
                }
            }
        }
    }

    if (outNewlyUnlocked) *outNewlyUnlocked = newlyUnlocked;
    if (!changed) return true;
    return UploadString(prov, Paths::ProfileStats(key.system, key.profile), Json::Stringify(statsRoot));
}

bool SyncEngine::ExportGseAchievements(ICloudProvider* prov,
                                       const GameKey& key,
                                       std::string& outGseJson) {
    outGseJson.clear();
    if (!prov || !prov->IsAuthenticated() || !key.valid()) return false;

    std::string statsStr;
    if (!DownloadString(prov, Paths::ProfileStats(key.system, key.profile), statsStr)) {
        return false;
    }
    Json::Value statsRoot = Json::Parse(statsStr);
    if (statsRoot.type != Json::Type::Object) return false;

    const auto& appObj = statsRoot[key.gameId];
    if (appObj.type != Json::Type::Object) return false;

    Json::Value out = Json::Object();
    auto putEarned = [&](const std::string& name, uint64_t ts) {
        if (name.empty()) return;
        Json::Value entry = Json::Object();
        Json::Value tBool; tBool.type = Json::Type::Bool; tBool.boolVal = true;
        entry.objVal["earned"] = tBool;
        entry.objVal["earned_time"] = Json::Number(static_cast<double>(ts));
        out.objVal[name] = std::move(entry);
    };

    // 1. Export named unlocked achievements from Steam blocks
    const auto& achArr = appObj["achievements"];
    if (achArr.type == Json::Type::Array) {
        for (const auto& blk : achArr.arrVal) {
            if (blk.type != Json::Type::Object) continue;
            uint32_t bits = static_cast<uint32_t>(blk["bits"].integer());
            const auto& times = blk["unlock_times"];
            const auto& names = blk["names"];
            if (names.type != Json::Type::Array) continue;
            for (size_t b = 0; b < names.arrVal.size() && b < 32; ++b) {
                if ((bits & (1u << b)) != 0) {
                    uint64_t ts = (times.type == Json::Type::Array && b < times.arrVal.size())
                        ? static_cast<uint64_t>(times.arrVal[b].integer()) : 0;
                    putEarned(names.arrVal[b].str(), ts);
                }
            }
        }
    }

    // 2. Export gse_achievements map
    const auto& gseMap = appObj["gse_achievements"];
    if (gseMap.type == Json::Type::Object) {
        for (const auto& [name, val] : gseMap.objVal) {
            if (val.type == Json::Type::Object && val["earned"].boolean()) {
                putEarned(name, static_cast<uint64_t>(val["earned_time"].integer()));
            }
        }
    }

    if (out.objVal.empty()) return false;
    outGseJson = Json::Stringify(out);
    return true;
}

// ============================================================================
// Resumable, non-destructive v3 -> v4 Migration
// ============================================================================

bool SyncEngine::MigrateV3ToV4(ICloudProvider* prov,
                               uint32_t steamAccountId,
                               const DeviceInfo& device,
                               MigrationState* outState,
                               MigrationProgressFn progressCb,
                               ShouldPauseFn shouldPauseFn) {
    if (!prov || !prov->IsAuthenticated() || steamAccountId == 0) return false;

    std::string acctStr = std::to_string(steamAccountId);
    MigrationState mig;
    std::string existingMig;
    if (DownloadString(prov, Paths::kMigrationInProgressFile, existingMig) &&
        Format::DeserializeMigrationState(existingMig, mig) &&
        mig.steamAccountId == steamAccountId) {
        // Resuming an interrupted migration: clear previous failedAppIds since
        // they are already queued in pendingAppIds for retry.
        mig.failedAppIds.clear();
        // Also ensure no v3 apps were missed by an older checkpoint
        std::unordered_set<std::string> known(mig.completedAppIds.begin(), mig.completedAppIds.end());
        known.insert(mig.pendingAppIds.begin(), mig.pendingAppIds.end());
        auto appFolders = prov->ListSubfolders(acctStr + "/");
        for (const auto& af : appFolders) {
            if (IsAllDigits(af) && af != "0" && known.count(af) == 0) {
                mig.pendingAppIds.push_back(af);
            }
        }
    } else {
        mig = MigrationState{};
        mig.steamAccountId = steamAccountId;
        mig.startedAt = NowUnix();
        auto appFolders = prov->ListSubfolders(acctStr + "/");
        for (const auto& af : appFolders) {
            if (IsAllDigits(af) && af != "0") mig.pendingAppIds.push_back(af);
        }
        if (!UploadString(prov, Paths::kMigrationInProgressFile, Format::SerializeMigrationState(mig))) {
            return false;
        }
    }

    const size_t total = mig.completedAppIds.size() + mig.pendingAppIds.size();
    std::vector<std::string> stillPending;
    std::vector<GameCatalogEntry> migratedCatalog;
    bool paused = false;

    for (size_t idx = 0; idx < mig.pendingAppIds.size(); ++idx) {
        if (shouldPauseFn && shouldPauseFn()) {
            for (size_t rem = idx; rem < mig.pendingAppIds.size(); ++rem) {
                stillPending.push_back(mig.pendingAppIds[rem]);
            }
            paused = true;
            break;
        }
        const auto& appIdStr = mig.pendingAppIds[idx];
        bool appOk = false;
        GameKey key{"steam", acctStr, appIdStr};

        // Skip re-migrating if this game already has a valid v4 state.json
        V4GameState existingV4;
        if (FetchGameState(prov, key, existingV4) && existingV4.cn > 0) {
            appOk = true;
            GameCatalogEntry ce;
            ce.system = key.system;
            ce.profile = key.profile;
            ce.gameId = key.gameId;
            ce.title = existingV4.title;
            ce.cn = existingV4.cn;
            ce.updatedAt = existingV4.updatedAt;
            ce.deviceName = existingV4.deviceName;
            ce.platform = existingV4.platform;
            ce.fileCount = static_cast<uint32_t>(existingV4.files.size());
            migratedCatalog.push_back(std::move(ce));
        }

        // Read v3 state.cloudredirect if present and not already migrated
        std::string v3StatePath = acctStr + "/" + appIdStr + "/state.cloudredirect";
        std::string v3StateJson;
        if (!appOk && DownloadString(prov, v3StatePath, v3StateJson)) {
            Json::Value root = Json::Parse(v3StateJson);
            const auto& filesObj = root["files"];
            uint64_t v3Cn = static_cast<uint64_t>(root["cn"].integer());
            if (v3Cn == 0) v3Cn = 1;

            Snapshot snap;
            snap.cn = v3Cn;
            snap.parentCn = 0;
            snap.timestamp = NowUnix();
            snap.deviceId = device.deviceId;
            snap.deviceName = device.deviceName;
            snap.platform = device.platform;
            snap.source = "migration";
            snap.note = "Migrated from CloudRedirect v3";

            std::atomic<bool> allBlobsOk{true};
            std::atomic<bool> midGamePaused{false};
            std::mutex snapMtx;
            std::unordered_set<std::string> uploadedShas;

            // Pre-list already uploaded v4 blobs so resuming a large game skips existing blobs
            {
                auto existingBlobs = prov->List(Paths::BlobsPrefix(key));
                for (const auto& fi : existingBlobs) {
                    std::string name = fi.path;
                    size_t slash = name.rfind('/');
                    if (slash != std::string::npos) name = name.substr(slash + 1);
                    if (name.size() >= 64) {
                        uploadedShas.insert(name.substr(0, 64));
                    }
                }
            }

            struct V3FileTask {
                std::string relPath;
                std::string sha1Hex;
                uint64_t ts = 0;
            };
            std::vector<V3FileTask> tasks;
            if (filesObj.type == Json::Type::Object) {
                tasks.reserve(filesObj.objVal.size());
                for (const auto& [relPath, fval] : filesObj.objVal) {
                    if (!Paths::IsSafeRelativePath(relPath)) continue;
                    tasks.push_back({relPath, fval["sha"].str(), static_cast<uint64_t>(fval["ts"].integer())});
                }
            }

            const size_t fileTotal = tasks.size();
            std::atomic<size_t> nextTask{0};
            std::atomic<size_t> filesDone{0};
            const size_t baseProcessed = mig.completedAppIds.size() + mig.failedAppIds.size();

            // Run up to 4 concurrent workers to saturate HTTP/2 connection pool (~4x faster on Drive)
            size_t workerCount = (fileTotal <= 1) ? 1 : std::min<size_t>(4, fileTotal);
            auto workerFn = [&]() {
                while (allBlobsOk.load(std::memory_order_relaxed)) {
                    if (shouldPauseFn && shouldPauseFn()) {
                        midGamePaused.store(true, std::memory_order_relaxed);
                        allBlobsOk.store(false, std::memory_order_relaxed);
                        return;
                    }
                    size_t ti = nextTask.fetch_add(1, std::memory_order_relaxed);
                    if (ti >= fileTotal) return;
                    const auto& task = tasks[ti];

                    std::vector<uint8_t> raw;
                    bool got = false;
                    if (!task.sha1Hex.empty()) {
                        got = prov->Download(acctStr + "/" + appIdStr + "/blobs/" + task.relPath + "/" + task.sha1Hex, raw);
                        if (!got) {
                            got = prov->Download(acctStr + "/" + appIdStr + "/blobs/" + task.sha1Hex, raw);
                        }
                    }
                    if (!got) {
                        got = prov->Download(acctStr + "/" + appIdStr + "/blobs/" + task.relPath, raw);
                    }
                    if (!got) {
                        allBlobsOk.store(false, std::memory_order_relaxed);
                        return;
                    }

                    BlobFileEntry be;
                    be.sha256 = Format::Sha256Bytes(raw);
                    be.sha1 = Sha1HexBytes(raw);
                    be.size = raw.size();
                    be.timestamp = task.ts;

                    std::vector<uint8_t> payload;
                    if (Format::TryCompressBlob(raw, payload)) {
                        be.compressed = true;
                        be.storedSize = payload.size();
                    } else {
                        be.compressed = false;
                        be.storedSize = raw.size();
                        payload = std::move(raw);
                    }

                    bool needUpload = false;
                    {
                        std::lock_guard<std::mutex> lk(snapMtx);
                        if (uploadedShas.insert(be.sha256).second) {
                            needUpload = true;
                        }
                    }
                    if (needUpload) {
                        std::string blobPath = Paths::BlobFile(key, be.sha256, be.compressed);
                        if (!prov->Upload(blobPath, payload.data(), payload.size())) {
                            std::lock_guard<std::mutex> lk(snapMtx);
                            uploadedShas.erase(be.sha256);
                            allBlobsOk.store(false, std::memory_order_relaxed);
                            return;
                        }
                    }

                    size_t fd = filesDone.fetch_add(1, std::memory_order_relaxed) + 1;
                    {
                        std::lock_guard<std::mutex> lk(snapMtx);
                        snap.files[task.relPath] = std::move(be);
                        if (progressCb && fileTotal > 3) {
                            std::string label = appIdStr + " • " + std::to_string(fd) + "/" + std::to_string(fileTotal) + " file";
                            progressCb(label, baseProcessed, total);
                        }
                    }
                }
            };

            if (workerCount <= 1) {
                workerFn();
            } else {
                std::vector<std::thread> workers;
                workers.reserve(workerCount);
                for (size_t w = 0; w < workerCount; ++w) workers.emplace_back(workerFn);
                for (auto& th : workers) th.join();
            }

            if (midGamePaused.load()) {
                for (size_t rem = idx; rem < mig.pendingAppIds.size(); ++rem) {
                    stillPending.push_back(mig.pendingAppIds[rem]);
                }
                paused = true;
                break;
            }

            if (allBlobsOk.load()) {
                V4GameState state;
                state.schemaVersion = kCurrentFormatVersion;
                state.cn = snap.cn;
                state.parentCn = 0;
                state.updatedAt = snap.timestamp;
                state.deviceId = device.deviceId;
                state.deviceName = device.deviceName;
                state.platform = device.platform;
                state.source = "migration";
                state.files = snap.files;
                state.recentSnapshots.push_back(snap.ToSummary());

                // Also fold optional v3 Steam root_token / file_tokens into state.json
                std::string rootTokTxt;
                if (DownloadString(prov, acctStr + "/" + appIdStr + "/root_token.cloudredirect", rootTokTxt)) {
                    std::istringstream iss(rootTokTxt);
                    std::string line;
                    while (std::getline(iss, line)) {
                        while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
                        if (!line.empty()) state.rootTokens.push_back(line);
                    }
                }
                std::string fileTokTxt;
                if (DownloadString(prov, acctStr + "/" + appIdStr + "/file_tokens.cloudredirect", fileTokTxt)) {
                    std::istringstream iss(fileTokTxt);
                    std::string line;
                    while (std::getline(iss, line)) {
                        while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
                        size_t sep = line.find('\t');
                        if (sep == std::string::npos) sep = line.find('=');
                        if (sep != std::string::npos && sep > 0) {
                            state.fileTokens[line.substr(0, sep)] = line.substr(sep + 1);
                        }
                    }
                }

                if (UploadString(prov, Paths::SnapshotFile(key, snap.cn), Format::SerializeSnapshot(snap)) &&
                    UploadString(prov, Paths::GameState(key), Format::SerializeGameState(state))) {
                    appOk = true;
                    GameCatalogEntry ce;
                    ce.system = key.system;
                    ce.profile = key.profile;
                    ce.gameId = key.gameId;
                    ce.cn = state.cn;
                    ce.updatedAt = state.updatedAt;
                    ce.deviceName = state.deviceName;
                    ce.platform = state.platform;
                    ce.fileCount = static_cast<uint32_t>(state.files.size());
                    migratedCatalog.push_back(std::move(ce));
                }
            }
        } else if (!appOk && prov->CheckExists(v3StatePath) == ICloudProvider::ExistsStatus::Missing) {
            // Empty v3 app folder (no saves); skip cleanly so it never blocks completion
            appOk = true;
        }

        if (appOk) {
            mig.completedAppIds.push_back(appIdStr);
        } else {
            mig.failedAppIds.push_back(appIdStr);
            stillPending.push_back(appIdStr);
        }

        if (progressCb) {
            size_t processed = mig.completedAppIds.size() + mig.failedAppIds.size();
            progressCb(appIdStr, processed, total);
        }

        // Persist checkpoint on failure or every 5 completed apps, preserving all remaining unvisited apps
        if (!appOk || (mig.completedAppIds.size() % 5 == 0)) {
            MigrationState checkpoint = mig;
            checkpoint.pendingAppIds = stillPending;
            for (size_t rem = idx + 1; rem < mig.pendingAppIds.size(); ++rem) {
                checkpoint.pendingAppIds.push_back(mig.pendingAppIds[rem]);
            }
            UploadString(prov, Paths::kMigrationInProgressFile, Format::SerializeMigrationState(checkpoint));
        }
    }

    mig.pendingAppIds = stillPending;
    if (paused) {
        UploadString(prov, Paths::kMigrationInProgressFile, Format::SerializeMigrationState(mig));
        if (outState) *outState = mig;
        return false;
    }
    if (outState) *outState = mig;

    if (!mig.failedAppIds.empty()) {
        return false;
    }

    // Migrate account-wide v3 Playtime & Achievements (<accountId>/0/stats.json + legacy per-app stats.json)
    // into v4 systems/steam/<accountId>/stats.json
    {
        Json::Value mergedStats = Json::Object();
        std::string existingV4Stats;
        if (DownloadString(prov, Paths::ProfileStats("steam", acctStr), existingV4Stats)) {
            Json::Value parsed = Json::Parse(existingV4Stats);
            if (parsed.type == Json::Type::Object) mergedStats = std::move(parsed);
        }

        bool statsChanged = false;
        std::string v3AcctStats;
        if (DownloadString(prov, acctStr + "/0/stats.json", v3AcctStats)) {
            Json::Value parsed = Json::Parse(v3AcctStats);
            if (parsed.type == Json::Type::Object) {
                for (const auto& [aid, val] : parsed.objVal) {
                    if (aid.empty() || aid == "0") continue;
                    // Copy v3 entry if not yet present in v4 stats.json
                    if (mergedStats.objVal.find(aid) == mergedStats.objVal.end()) {
                        mergedStats.objVal[aid] = val;
                        statsChanged = true;
                    }
                }
            }
        }
        // Fallback: check legacy per-app <accountId>/<appId>/stats.json for apps not yet in mergedStats
        for (const auto& aid : mig.completedAppIds) {
            if (aid.empty() || aid == "0") continue;
            if (mergedStats.objVal.find(aid) != mergedStats.objVal.end()) continue;
            std::string perAppStats;
            if (DownloadString(prov, acctStr + "/" + aid + "/stats.json", perAppStats)) {
                Json::Value parsed = Json::Parse(perAppStats);
                if (parsed.type == Json::Type::Object) {
                    mergedStats.objVal[aid] = std::move(parsed);
                    statsChanged = true;
                }
            }
        }
        if (statsChanged && !mergedStats.objVal.empty()) {
            UploadString(prov, Paths::ProfileStats("steam", acctStr), Json::Stringify(mergedStats));
        }
    }

    // Register Steam profile, rebuild full v4 catalog in registry.json, and finalize v4 root markers
    ProfileInfo steamProf;
    steamProf.system = "steam";
    steamProf.profileId = acctStr;
    steamProf.displayName = "Steam " + acctStr;
    UpsertProfile(prov, steamProf, device);
    if (!InitV4Cloud(prov, device)) return false;

    std::vector<GameCatalogEntry> fullCatalog;
    ListCatalogGames(prov, fullCatalog, /*forceRescan=*/true);

    prov->Remove(Paths::kMigrationInProgressFile);
    return true;
}

} // namespace CloudRedirectV4
