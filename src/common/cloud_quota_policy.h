#pragma once

#include "app_state.h"
#include "cloud_storage.h"
#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

namespace CloudIntercept {

// Namespace apps may lack PICS data (ufs.quota/maxnumfiles default to 0,
// causing over-quota eviction). Inject cached PICS values or fallback.
inline constexpr uint64_t kFallbackQuotaBytes    = 1073741824ULL;      // 1 GB
inline constexpr uint32_t kFallbackMaxFiles      = 10000;

// Fixed, idempotent per-root budget: generous enough that any real save game stays
// under it, and not derived from the live value (deriving from the current cap
// compounds: 20->80->320...).
inline constexpr uint32_t kCollisionFilesPerRoot = 256;
inline constexpr uint64_t kCollisionBytesPerRoot = 64ull * 1024 * 1024; // 64 MB

// Pure calculation of the effective quota after multi-root collision floor
// (2+ AutoCloud savefiles rules resolving to the same dir).
inline void ComputeEffectiveCollisionQuota(uint32_t ruleCount,
                                           uint32_t picsFiles, uint64_t picsBytes,
                                           uint32_t& outFiles, uint64_t& outBytes) {
    outFiles = picsFiles;
    outBytes = picsBytes;
    if (ruleCount < 2) return;
    uint32_t floorFiles = ruleCount * kCollisionFilesPerRoot;
    uint64_t floorBytes = static_cast<uint64_t>(ruleCount) * kCollisionBytesPerRoot;
    if (floorFiles > outFiles) outFiles = floorFiles;
    if (floorBytes > outBytes) outBytes = floorBytes;
}

// Number of AutoCloud savefiles rules declared for this app.
uint32_t CountSaveFilesRules(uint32_t accountId, uint32_t appId);

// Effective quota after multi-root collision floor (2+ rules -> same dir).
// Used by both quota injection and eviction prediction.
void EffectiveQuotaForCollision(uint32_t accountId, uint32_t appId,
                                uint32_t picsFiles, uint64_t picsBytes,
                                uint32_t& outFiles, uint64_t& outBytes);

bool EnsureAppQuotaInjected(uint32_t accountId, uint32_t appId,
                            CloudStorage::CloudAppState* cloudState);

// Inject savefiles rules so AutoCloud exit-sync builds a valid file-root tree.
void EnsureSaveFilesInjected(uint32_t appId);

// Clear cached savefiles-injected set (called on shutdown).
void ResetSaveFilesInjectedCache();

// Native over-quota eviction (mirrors YldOnAppExit). Mutates `files`; returns evicted.
// Sorted by root index then path; 0 maxNumFiles = no eviction.
std::vector<std::string> ApplyNativeOverQuotaEviction(
    uint32_t accountId, uint32_t appId,
    std::unordered_map<std::string, CloudStorage::FileEntry>& files,
    uint64_t quotaBytes, uint32_t maxNumFiles);

} // namespace CloudIntercept
