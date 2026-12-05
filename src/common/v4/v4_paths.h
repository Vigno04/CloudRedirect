#pragma once

#include "v4_types.h"

#include <cstdio>
#include <string>

namespace CloudRedirectV4 {
namespace Paths {

inline constexpr const char* kFormatVersionFile = "FORMAT_VERSION.txt";
inline constexpr const char* kReadmeFile = "README.txt";
inline constexpr const char* kRegistryFile = "registry.json";
inline constexpr const char* kMigrationInProgressFile = "MIGRATION_IN_PROGRESS.json";

inline std::string SystemRoot(const std::string& system) {
    return "systems/" + system + "/";
}

inline std::string ProfileRoot(const std::string& system, const std::string& profile) {
    return "systems/" + system + "/" + profile + "/";
}

inline std::string ProfileMeta(const std::string& system, const std::string& profile) {
    return ProfileRoot(system, profile) + "profile.json";
}

inline std::string ProfileStats(const std::string& system, const std::string& profile) {
    return ProfileRoot(system, profile) + "stats.json";
}

inline std::string ActivityYear(const std::string& system, const std::string& profile, int year) {
    return ProfileRoot(system, profile) + "activity/" + std::to_string(year) + ".json";
}

inline std::string GameRoot(const GameKey& key) {
    return "systems/" + key.system + "/" + key.profile + "/" + key.gameId + "/";
}

inline std::string GameMeta(const GameKey& key) {
    return GameRoot(key) + "game.json";
}

inline std::string GameState(const GameKey& key) {
    return GameRoot(key) + "state.json";
}

inline std::string SnapshotsPrefix(const GameKey& key) {
    return GameRoot(key) + "snapshots/";
}

inline std::string SnapshotFile(const GameKey& key, uint64_t cn) {
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%06llu.json", static_cast<unsigned long long>(cn));
    return SnapshotsPrefix(key) + buf;
}

inline std::string BlobsPrefix(const GameKey& key) {
    return GameRoot(key) + "blobs/";
}

inline std::string BlobFile(const GameKey& key, const std::string& sha256, bool compressed) {
    return BlobsPrefix(key) + sha256 + (compressed ? ".z" : "");
}

// Local-only limbo directory for unmapped emulator profiles (e.g. new Eden UUID).
inline std::string PendingProfileRoot(const std::string& localV4Root,
                                      const std::string& system,
                                      const std::string& localProfileId) {
    std::string base = localV4Root;
    if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
    return base + "pending_profiles/" + system + "/" + localProfileId + "/";
}

inline std::string PendingProfileGameDir(const std::string& localV4Root,
                                         const std::string& system,
                                         const std::string& localProfileId,
                                         const std::string& gameId) {
    return PendingProfileRoot(localV4Root, system, localProfileId) + gameId + "/";
}

// Validate a relative save file path (reject traversal, empty, absolute, repeated prefix).
bool IsSafeRelativePath(const std::string& rel);

// True if a path has a repeated >=3-segment directory prefix (unpack/pack corruption).
bool HasRepeatedPrefix(const std::string& rel);

} // namespace Paths
} // namespace CloudRedirectV4
