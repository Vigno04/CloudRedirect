#include "cloud_quota_policy.h"
#include "autocloud_scan.h"
#include "autocloud_util.h"
#include "cloud_intercept.h"
#include "steam_kv_injector.h"
#include "log.h"

#include <algorithm>
#include <climits>
#include <ctime>
#include <limits>
#include <mutex>
#include <unordered_set>

namespace CloudIntercept {

uint32_t CountSaveFilesRules(uint32_t accountId, uint32_t appId) {
    std::string steamPath = CloudIntercept::GetSteamPath();
    if (steamPath.empty()) return 0;
    try {
        auto rules = AutoCloudScan::GetRules(steamPath, appId, accountId);
        return static_cast<uint32_t>(rules.size());
    } catch (...) {
        return 0;
    }
}

void EffectiveQuotaForCollision(uint32_t accountId, uint32_t appId,
                                uint32_t picsFiles, uint64_t picsBytes,
                                uint32_t& outFiles, uint64_t& outBytes) {
    ComputeEffectiveCollisionQuota(CountSaveFilesRules(accountId, appId),
                                   picsFiles, picsBytes, outFiles, outBytes);
}

bool EnsureAppQuotaInjected(uint32_t accountId, uint32_t appId,
                            CloudStorage::CloudAppState* cloudState) {
    if (!SteamKvInjector::IsReady()) {
        LOG("[NS] EnsureAppQuotaInjected app=%u: KV injector not ready", appId);
        return false;
    }

    // Multi-root collision (2+ rules -> same dir): raise maxnumfiles floor below
    // to prevent native's double-count eviction. See ApplyNativeOverQuotaEviction.
    uint64_t existingQuota = 0;
    uint32_t existingFiles = 0;
    bool readOk = SteamKvInjector::ReadAppQuota(appId, existingQuota, existingFiles);

    if (readOk && existingQuota > 0 && existingFiles > 0) {
        if (cloudState &&
            (cloudState->quota.quotaBytes != existingQuota ||
             cloudState->quota.maxNumFiles != existingFiles)) {
            cloudState->quota.quotaBytes = existingQuota;
            cloudState->quota.maxNumFiles = existingFiles;
            cloudState->quota.fetchedAtUnix = static_cast<uint64_t>(time(nullptr));
            cloudState->quota.lastSeenBuildId = cloudState->appBuildId;
            LOG("[NS] EnsureAppQuotaInjected app=%u: caching PICS quota=%llu files=%u (publish deferred to next batch)",
                appId, (unsigned long long)existingQuota, existingFiles);
            // Quota persisted on next CompleteBatch; async publish risks overwriting newer state.
        }
        LOG("[NS] EnsureAppQuotaInjected app=%u: Steam has quota=%llu files=%u",
            appId, (unsigned long long)existingQuota, existingFiles);

        // Multi-root collision floor: raise live maxnumfiles to match eviction logic.
        {
            uint32_t effFiles = 0;
            uint64_t effBytes = 0;
            EffectiveQuotaForCollision(accountId, appId, existingFiles, existingQuota,
                                       effFiles, effBytes);
            if (effFiles > existingFiles) {
                LOG("[NS] EnsureAppQuotaInjected app=%u: multi-root collision -- "
                    "raising maxnumfiles %u -> %u, quota -> %llu",
                    appId, existingFiles, effFiles, (unsigned long long)effBytes);
                SteamKvInjector::EnsureMaxNumFilesFloor(appId, effFiles, effBytes);
                // Do NOT write the inflated floor into cloudState->quota: that value
                // propagates cross-machine and must stay the real developer PICS
                // value (already cached above).
            }
        }
        return true;
    }

    uint64_t injectQuota = kFallbackQuotaBytes;
    uint32_t injectFiles = kFallbackMaxFiles;
    const char* source = "fallback";

    if (cloudState && CloudStorage::QuotaConfigIsUsable(cloudState->quota)) {
        injectQuota = cloudState->quota.quotaBytes;
        injectFiles = cloudState->quota.maxNumFiles;
        source = "cached";
    }

    LOG("[NS] EnsureAppQuotaInjected app=%u: no PICS quota (readOk=%d existing=%llu/%u) "
        "-- injecting %s %lluB / %u files",
        appId, readOk ? 1 : 0,
        (unsigned long long)existingQuota, existingFiles,
        source, (unsigned long long)injectQuota, injectFiles);

    return SteamKvInjector::InjectAppQuota(appId, injectQuota, injectFiles);
}

static std::unordered_set<uint32_t> g_saveFilesInjected;
static std::mutex g_saveFilesInjectedMutex;

void EnsureSaveFilesInjected(uint32_t appId) {
    {
        std::lock_guard<std::mutex> lock(g_saveFilesInjectedMutex);
        if (g_saveFilesInjected.count(appId)) return;
    }

    if (!SteamKvInjector::IsReady()) return;

    std::string steamPath = CloudIntercept::GetSteamPath();
    if (steamPath.empty()) return;

    auto rules = AutoCloudScan::GetRules(steamPath, appId);
    if (rules.empty()) return;

    std::vector<SteamKvInjector::SaveFileRule> kvRules;
    kvRules.reserve(rules.size());
    for (const auto& r : rules) {
        SteamKvInjector::SaveFileRule sr;
        sr.root = r.root;
        sr.path = r.path;
        sr.pattern = r.pattern;
        sr.recursive = r.recursive;
        sr.platforms = r.platforms;
        kvRules.push_back(std::move(sr));
    }

    if (SteamKvInjector::InjectSaveFiles(appId, kvRules)) {
        std::lock_guard<std::mutex> lock(g_saveFilesInjectedMutex);
        g_saveFilesInjected.insert(appId);
    }
}

void ResetSaveFilesInjectedCache() {
    std::lock_guard<std::mutex> lock(g_saveFilesInjectedMutex);
    g_saveFilesInjected.clear();
}

std::vector<std::string> ApplyNativeOverQuotaEviction(
        uint32_t accountId, uint32_t appId,
        std::unordered_map<std::string, CloudStorage::FileEntry>& files,
        uint64_t quotaBytes, uint32_t maxNumFiles) {
    std::vector<std::string> evicted;
    if (files.empty()) return evicted;

    // No authoritative developer file cap -> don't evict (matches native when the
    // dev set no ufs limit; also the only safe choice when CR can't read PICS,
    // e.g. Linux KvInjector cache-null and no quota propagated via cloud state).
    if (maxNumFiles == 0) {
        LOG("[NS] over-quota eviction app=%u: no authoritative maxnumfiles, skipping", appId);
        return evicted;
    }
    // native also subtracts apireservefiles/apireservebytes; these are 0 for the
    // namespace apps we handle (not present in PICS ufs), so treat as 0. If a
    // future app sets them, add a SteamKvInjector::ReadAppReserves and subtract.
    const uint64_t apiReserveBytes = 0;
    const uint32_t apiReserveFiles = 0;

    // Determine each file's root set (instances) using the SAME rule matching the
    // changelist uses, so serving and eviction agree.
    std::string steamPath = CloudIntercept::GetSteamPath();
    std::vector<AutoCloudUtil::AutoCloudRuleNative> rules;
    if (!steamPath.empty()) {
        try { rules = AutoCloudScan::GetRules(steamPath, appId, accountId); }
        catch (...) {}
    }
    // Build the ordered, lowercased distinct root list (root index = native's
    // sort key field). Order is the rule order, which is how native indexes roots.
    std::vector<std::string> rootOrder;
    auto rootIndexOf = [&](const std::string& tok) -> int {
        for (size_t i = 0; i < rootOrder.size(); ++i)
            if (rootOrder[i] == tok) return (int)i;
        rootOrder.push_back(tok);
        return (int)rootOrder.size() - 1;
    };

    struct RuleRoot { std::string token, cloudPath, pattern; bool recursive; };
    std::vector<RuleRoot> ruleRoots;
    for (const auto& r : rules) {
        const std::string& raw = !r.cloudRoot.empty() ? r.cloudRoot : r.root;
        if (raw.empty()) continue;
        RuleRoot rr;
        rr.token = "%" + raw + "%";
        std::string p = r.path;
        for (auto& c : p) if (c == '\\') c = '/';
        while (!p.empty() && p.front() == '/') p.erase(0, 1);
        while (!p.empty() && p.back() == '/') p.pop_back();
        rr.cloudPath = p;
        rr.pattern = r.pattern.empty() ? "*" : r.pattern;
        rr.recursive = r.recursive;
        ruleRoots.push_back(std::move(rr));
        rootIndexOf(AutoCloudUtil::ToLowerAscii(raw));
    }

    auto rootsForFile = [&](const std::string& filename) -> std::vector<std::string> {
        std::vector<std::string> out;
        for (const auto& rr : ruleRoots) {
            std::string rel;
            if (rr.cloudPath.empty()) rel = filename;
            else {
                std::string pfx = rr.cloudPath + "/";
                if (filename.size() <= pfx.size() ||
                    AutoCloudUtil::ToLowerAscii(filename.substr(0, pfx.size())) !=
                        AutoCloudUtil::ToLowerAscii(pfx)) continue;
                rel = filename.substr(pfx.size());
            }
            if (!rr.recursive && rel.find('/') != std::string::npos) continue;
            std::string leaf = rel;
            size_t s = leaf.rfind('/');
            if (s != std::string::npos) leaf = leaf.substr(s + 1);
            const std::string& target =
                rr.pattern.find('/') == std::string::npos ? leaf : rel;
            if (!AutoCloudUtil::WildcardMatchInsensitive(rr.pattern, target)) continue;
            if (std::find(out.begin(), out.end(), rr.token) == out.end())
                out.push_back(rr.token);
        }
        return out;
    };

    // Per-file descriptor sorted like native. `instances` = matching rule count;
    // a file matched by 2 rules costs 2 against the budget.
    struct FileInst {
        std::string name;
        int firstRootIdx;     // smallest matching root index (native's sort key)
        uint32_t instances;   // = number of matching rule roots
        uint64_t size;
    };
    std::vector<FileInst> ordered;
    ordered.reserve(files.size());
    for (const auto& [name, fe] : files) {
        std::vector<std::string> roots = rootsForFile(name);
        uint32_t inst = roots.empty() ? 1u : (uint32_t)roots.size();
        int firstIdx = INT_MAX;
        for (const auto& tok : roots) {
            std::string lower = AutoCloudUtil::ToLowerAscii(
                tok.substr(1, tok.size() >= 2 ? tok.size() - 2 : 0)); // strip %%
            for (size_t i = 0; i < rootOrder.size(); ++i)
                if (rootOrder[i] == lower) { firstIdx = (std::min)(firstIdx, (int)i); break; }
        }
        if (firstIdx == INT_MAX) firstIdx = 0;
        ordered.push_back({name, firstIdx, inst, fe.size});
    }
    std::sort(ordered.begin(), ordered.end(), [](const FileInst& a, const FileInst& b) {
        if (a.firstRootIdx != b.firstRootIdx) return a.firstRootIdx < b.firstRootIdx;
        return AutoCloudUtil::ToLowerAscii(a.name) < AutoCloudUtil::ToLowerAscii(b.name);
    });

    // Budget walk: native decrements the file budget by `instances` and the byte
    // budget by size*instances per file; the first file to push either below zero,
    // and all after it, are evicted.
    int64_t fileBudget = (int64_t)maxNumFiles - (int64_t)apiReserveFiles;
    uint64_t byteBudget = (quotaBytes > apiReserveBytes)
        ? (quotaBytes - apiReserveBytes) : 0;
    bool evicting = false;
    for (const auto& fi : ordered) {
        if (!evicting) {
            uint64_t inst = static_cast<uint64_t>(fi.instances);
            bool mulOverflow = (inst > 0 && fi.size > (std::numeric_limits<uint64_t>::max)() / inst);
            uint64_t cost = mulOverflow ? (std::numeric_limits<uint64_t>::max)() : (fi.size * inst);
            if (cost > byteBudget) {
                byteBudget = 0;
                evicting = true;
            } else {
                byteBudget -= cost;
            }
            fileBudget -= static_cast<int64_t>(fi.instances);
            if (fileBudget < 0) evicting = true;
        }
        if (evicting) {
            LOG("[NS] over-quota eviction app=%u: removing '%s' from cloud (instances=%u, size=%llu, maxnumfiles=%u)",
                appId, fi.name.c_str(), fi.instances,
                (unsigned long long)fi.size, maxNumFiles);
            files.erase(fi.name);
            evicted.push_back(fi.name);
        }
    }
    return evicted;
}

} // namespace CloudIntercept
