#pragma once

#include "v4_types.h"
#include "../cloud_provider.h"

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace CloudRedirectV4 {

class SyncEngine {
public:
    // --- Format detection & initialization ---
    static CloudFormatCheck DetectCloudFormat(ICloudProvider* prov);
    static bool InitV4Cloud(ICloudProvider* prov, const DeviceInfo& device);

    // --- Registry & profiles ---
    static bool LoadRegistry(ICloudProvider* prov, Registry& out);
    static bool SaveRegistry(ICloudProvider* prov, const Registry& reg);
    static bool UpsertProfile(ICloudProvider* prov, const ProfileInfo& profile, const DeviceInfo& device);
    static bool UpsertCatalogEntry(ICloudProvider* prov, const GameCatalogEntry& entry);
    // Fast 1-GET game listing via registry.json catalog; falls back to folder scan if catalog is empty.
    static bool ListCatalogGames(ICloudProvider* prov,
                                 std::vector<GameCatalogEntry>& out,
                                 bool forceRescan = false);

    // Returns mapped cloud profileId for (system, deviceId, localProfileId), or "" if unmapped.
    static std::string ResolveLocalProfile(const Registry& reg,
                                           const std::string& system,
                                           const std::string& deviceId,
                                           const std::string& localProfileId);

    // --- Profile Limbo (unmapped emulator profiles, e.g. new Eden UUID) ---
    static bool StagePendingProfileSave(const std::string& localV4Root,
                                        const std::string& system,
                                        const std::string& localProfileId,
                                        const std::string& gameId,
                                        const std::string& sourceSaveDir);

    static std::vector<PendingProfileEntry> ListPendingProfiles(const std::string& localV4Root);

    // Maps (deviceId, localProfileId) -> cloudProfileId, updates registry/profile.json,
    // and flushes all staged games from limbo to the cloud.
    static bool AssignPendingProfile(ICloudProvider* prov,
                                     const std::string& localV4Root,
                                     const std::string& system,
                                     const std::string& localProfileId,
                                     const std::string& cloudProfileId,
                                     const std::string& displayName,
                                     const PushOptions& opts,
                                     int* outFlushedGames = nullptr);

    // --- Game state & Git-style snapshots ---
    static bool FetchGameState(ICloudProvider* prov, const GameKey& key, V4GameState& out);
    static bool FetchSnapshot(ICloudProvider* prov, const GameKey& key, uint64_t cn, Snapshot& out);
    static bool DownloadGameFile(ICloudProvider* prov,
                                 const GameKey& key,
                                 const BlobFileEntry& entry,
                                 std::vector<uint8_t>& out);

    static PullResult PullGame(ICloudProvider* prov,
                               const GameKey& key,
                               const std::string& localSaveDir,
                               const std::string& localV4Root);

    static PushResult PushGame(ICloudProvider* prov,
                               const GameKey& key,
                               const std::string& localSaveDir,
                               const std::string& localV4Root,
                               const PushOptions& opts);

    // Non-destructive rollback: restores targetCn blobs to localSaveDir and publishes new CN.
    static PushResult RollbackGame(ICloudProvider* prov,
                                   const GameKey& key,
                                   uint64_t targetCn,
                                   const std::string& localSaveDir,
                                   const std::string& localV4Root,
                                   const PushOptions& opts);

    static bool PinSnapshot(ICloudProvider* prov,
                            const GameKey& key,
                            uint64_t targetCn,
                            bool pinned);

    // --- Activity / Playtime log (for charts & heatmaps across all systems) ---
    static bool RecordSession(ICloudProvider* prov,
                              const std::string& system,
                              const std::string& profileId,
                              const std::string& localV4Root,
                              const ActivitySession& session);

    static bool LoadActivityYear(ICloudProvider* prov,
                                 const std::string& system,
                                 const std::string& profileId,
                                 int year,
                                 std::vector<ActivitySession>& out);

    // --- Bidirectional GSE achievements.json merge (BitwiseOr) & export ---
    static bool MergeGseAchievements(ICloudProvider* prov,
                                     const GameKey& key,
                                     const std::string& gseJsonContent,
                                     int* outNewlyUnlocked = nullptr);

    static bool ExportGseAchievements(ICloudProvider* prov,
                                      const GameKey& key,
                                      std::string& outGseJson);

    // --- Resumable, non-destructive v3 -> v4 migration ---
    using MigrationProgressFn = std::function<void(const std::string& appId, size_t done, size_t total)>;
    using ShouldPauseFn = std::function<bool()>;
    static bool MigrateV3ToV4(ICloudProvider* prov,
                              uint32_t steamAccountId,
                              const DeviceInfo& device,
                              MigrationState* outState = nullptr,
                              MigrationProgressFn progressCb = nullptr,
                              ShouldPauseFn shouldPauseFn = nullptr);
};

} // namespace CloudRedirectV4
