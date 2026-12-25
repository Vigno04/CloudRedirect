#include "v4_bridge.h"
#include "v4_sync_engine.h"

#include "../file_util.h"
#include "../json.h"

#include <algorithm>
#include <cctype>
#include <ctime>
#include <filesystem>
#include <fstream>
#include <mutex>
#include <sstream>

namespace fs = std::filesystem;

namespace CloudRedirectV4 {

namespace {

std::mutex g_bridgeStoreMtx;

uint64_t NowUnixBridge() {
    return static_cast<uint64_t>(std::time(nullptr));
}

std::string NormalizeLower(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    return s;
}

std::string JoinConfigPath(const std::string& configDir, const std::string& filename) {
    std::string base = configDir;
    if (!base.empty() && base.back() != '/' && base.back() != '\\') base += '/';
    return base + filename;
}

bool WriteStringAtomic(const fs::path& dest, const std::string& content) {
    std::error_code ec;
    if (dest.has_parent_path()) fs::create_directories(dest.parent_path(), ec);
    return FileUtil::AtomicWriteText(FileUtil::PathToUtf8(dest), content);
}

Json::Value LoadJsonObjectFile(const fs::path& p) {
    std::ifstream f(p, std::ios::binary);
    if (!f) return Json::Object();
    std::ostringstream ss;
    ss << f.rdbuf();
    Json::Value v = Json::Parse(ss.str());
    return (v.type == Json::Type::Object) ? std::move(v) : Json::Object();
}

Json::Value LoadAppsStore(const std::string& configDir) {
    Json::Value root = LoadJsonObjectFile(FileUtil::Utf8ToPath(JoinConfigPath(configDir, "bridge_apps.json")));
    if (root["approved"].type != Json::Type::Object) root.objVal["approved"] = Json::Object();
    if (root["pending"].type != Json::Type::Object) root.objVal["pending"] = Json::Object();
    if (root["blocked"].type != Json::Type::Object) root.objVal["blocked"] = Json::Object();
    return root;
}

bool SaveAppsStore(const std::string& configDir, const Json::Value& root) {
    return WriteStringAtomic(FileUtil::Utf8ToPath(JoinConfigPath(configDir, "bridge_apps.json")),
                             Json::Stringify(root));
}

Json::Value LoadSessionsStore(const std::string& configDir) {
    return LoadJsonObjectFile(FileUtil::Utf8ToPath(JoinConfigPath(configDir, "bridge_sessions.json")));
}

bool SaveSessionsStore(const std::string& configDir, const Json::Value& root) {
    return WriteStringAtomic(FileUtil::Utf8ToPath(JoinConfigPath(configDir, "bridge_sessions.json")),
                             Json::Stringify(root));
}

std::string ResolveCloudProfile(ICloudProvider* prov,
                                const std::string& system,
                                const std::string& deviceId,
                                const std::string& localProfile) {
    if (localProfile.empty()) return {};
    if (system == "steam") return localProfile;
    Registry reg;
    if (!SyncEngine::LoadRegistry(prov, reg)) return {};
    return SyncEngine::ResolveLocalProfile(reg, system, deviceId, localProfile);
}

} // namespace

BridgeAppLists DesktopBridge::ListApps(const std::string& configDir) {
    BridgeAppLists out;
    Json::Value root = LoadAppsStore(configDir);

    auto readBucket = [](const Json::Value& obj, const char* tsKey, std::vector<BridgeAppRecord>& dst) {
        if (obj.type != Json::Type::Object) return;
        for (const auto& [k, v] : obj.objVal) {
            if (v.type != Json::Type::Object) continue;
            BridgeAppRecord r;
            r.appId = v["app_id"].str().empty() ? k : v["app_id"].str();
            r.appName = v["app_name"].str().empty() ? r.appId : v["app_name"].str();
            r.system = v["system"].str().empty() ? "*" : v["system"].str();
            r.timestamp = static_cast<uint64_t>(v[tsKey].integer());
            dst.push_back(std::move(r));
        }
    };

    readBucket(root["approved"], "approved_at", out.approved);
    readBucket(root["pending"], "requested_at", out.pending);
    readBucket(root["blocked"], "blocked_at", out.blocked);
    return out;
}

bool DesktopBridge::IsAppBlocked(const std::string& configDir, const std::string& appId) {
    if (appId.empty()) return false;
    Json::Value root = LoadAppsStore(configDir);
    return root["blocked"].has(appId);
}

bool DesktopBridge::IsAppApproved(const std::string& configDir,
                                  const std::string& appId,
                                  const std::string& system) {
    if (appId.empty()) return false;
    Json::Value root = LoadAppsStore(configDir);
    if (root["blocked"].has(appId)) return false;
    if (!root["approved"].has(appId)) return false;
    const auto& rec = root["approved"][appId];
    std::string allowed = rec["system"].str();
    if (allowed.empty() || allowed == "*") return true;
    return NormalizeLower(allowed) == NormalizeLower(system);
}

bool DesktopBridge::RecordPendingApp(const std::string& configDir,
                                     const std::string& appId,
                                     const std::string& appName,
                                     const std::string& system) {
    if (appId.empty()) return false;
    Json::Value root = LoadAppsStore(configDir);
    if (root["approved"].has(appId) || root["blocked"].has(appId)) return true;

    Json::Value rec = Json::Object();
    rec.objVal["app_id"] = Json::String(appId);
    rec.objVal["app_name"] = Json::String(appName.empty() ? appId : appName);
    rec.objVal["system"] = Json::String(system.empty() ? "*" : NormalizeLower(system));
    rec.objVal["requested_at"] = Json::Number(static_cast<double>(NowUnixBridge()));
    root.objVal["pending"].objVal[appId] = std::move(rec);
    return SaveAppsStore(configDir, root);
}

bool DesktopBridge::ApproveApp(const std::string& configDir,
                               const std::string& appId,
                               const std::string& appName,
                               const std::string& allowedSystem) {
    if (appId.empty()) return false;
    Json::Value root = LoadAppsStore(configDir);
    std::string finalName = appName;
    if (finalName.empty() && root["pending"].has(appId)) {
        finalName = root["pending"][appId]["app_name"].str();
    }
    if (finalName.empty() && root["blocked"].has(appId)) {
        finalName = root["blocked"][appId]["app_name"].str();
    }
    if (finalName.empty()) finalName = appId;

    root.objVal["pending"].objVal.erase(appId);
    root.objVal["blocked"].objVal.erase(appId);

    Json::Value rec = Json::Object();
    rec.objVal["app_id"] = Json::String(appId);
    rec.objVal["app_name"] = Json::String(finalName);
    rec.objVal["system"] = Json::String(allowedSystem.empty() ? "*" : NormalizeLower(allowedSystem));
    rec.objVal["approved_at"] = Json::Number(static_cast<double>(NowUnixBridge()));
    root.objVal["approved"].objVal[appId] = std::move(rec);
    return SaveAppsStore(configDir, root);
}

bool DesktopBridge::BlockApp(const std::string& configDir,
                             const std::string& appId,
                             const std::string& appName) {
    if (appId.empty()) return false;
    Json::Value root = LoadAppsStore(configDir);
    std::string finalName = appName;
    if (finalName.empty() && root["pending"].has(appId)) {
        finalName = root["pending"][appId]["app_name"].str();
    }
    if (finalName.empty() && root["approved"].has(appId)) {
        finalName = root["approved"][appId]["app_name"].str();
    }
    if (finalName.empty()) finalName = appId;

    root.objVal["pending"].objVal.erase(appId);
    root.objVal["approved"].objVal.erase(appId);

    Json::Value rec = Json::Object();
    rec.objVal["app_id"] = Json::String(appId);
    rec.objVal["app_name"] = Json::String(finalName);
    rec.objVal["blocked_at"] = Json::Number(static_cast<double>(NowUnixBridge()));
    root.objVal["blocked"].objVal[appId] = std::move(rec);
    return SaveAppsStore(configDir, root);
}

bool DesktopBridge::RevokeApp(const std::string& configDir, const std::string& appId) {
    if (appId.empty()) return false;
    Json::Value root = LoadAppsStore(configDir);
    root.objVal["approved"].objVal.erase(appId);
    root.objVal["pending"].objVal.erase(appId);
    root.objVal["blocked"].objVal.erase(appId);
    return SaveAppsStore(configDir, root);
}

BridgePreLaunchResult DesktopBridge::PreLaunch(ICloudProvider* prov,
                                               const std::string& configDir,
                                               const std::string& localV4Root,
                                               const BridgeRequest& req) {
    BridgePreLaunchResult res;
    std::string sys = NormalizeLower(req.system);
    if (req.appId.empty() || sys.empty() || req.gameId.empty() || req.saveDir.empty()) {
        res.error = "Missing required bridge parameters (app_id, system, game_id, save_dir)";
        return res;
    }
    if (!IsSafePathSegment(sys) || !IsSafePathSegment(req.gameId) ||
        (!req.localProfile.empty() && !IsSafePathSegment(req.localProfile))) {
        res.error = "Invalid path segment in bridge parameters";
        return res;
    }

    if (IsAppBlocked(configDir, req.appId)) {
        res.blocked = true;
        res.error = "App blocked in CloudRedirect";
        return res;
    }
    if (!IsAppApproved(configDir, req.appId, sys)) {
        RecordPendingApp(configDir, req.appId, req.appName, sys);
        res.approvalRequired = true;
        res.error = "App not yet approved in CloudRedirect (open CloudRedirect -> Cloud v4 to approve)";
        return res;
    }

    if (!prov || !prov->IsAuthenticated()) {
        res.error = "Cloud provider not authenticated";
        return res;
    }

    std::string cloudProfile = ResolveCloudProfile(prov, sys, req.device.deviceId, req.localProfile);
    if (cloudProfile.empty()) {
        res.ok = true;
        res.profileUnmapped = true;
        return res;
    }
    res.cloudProfile = cloudProfile;

    // Record active session start for automatic playtime tracking on PostExit.
    {
        std::lock_guard<std::mutex> lk(g_bridgeStoreMtx);
        Json::Value sessions = LoadSessionsStore(configDir);
        std::string sessionKey = sys + "/" + cloudProfile + "/" + req.gameId;
        Json::Value sObj = Json::Object();
        sObj.objVal["start_ts"] = Json::Number(static_cast<double>(NowUnixBridge()));
        sObj.objVal["app_id"] = Json::String(req.appId);
        sObj.objVal["device_id"] = Json::String(req.device.deviceId);
        sObj.objVal["platform"] = Json::String(req.device.platform);
        sessions.objVal[sessionKey] = std::move(sObj);
        SaveSessionsStore(configDir, sessions);
    }

    GameKey key{sys, cloudProfile, req.gameId};
    PullResult pr = SyncEngine::PullGame(prov, key, req.saveDir, localV4Root);
    res.ok = pr.ok;
    res.hadNewer = pr.hadNewer;
    res.cloudCn = pr.cloudCn;
    res.downloadedBlobs = pr.downloadedBlobs;
    res.skippedUnchanged = pr.skippedUnchanged;
    res.error = pr.error;
    return res;
}

BridgePostExitResult DesktopBridge::PostExit(ICloudProvider* prov,
                                             const std::string& configDir,
                                             const std::string& localV4Root,
                                             const BridgeRequest& req) {
    BridgePostExitResult res;
    std::string sys = NormalizeLower(req.system);
    if (req.appId.empty() || sys.empty() || req.gameId.empty() || req.saveDir.empty()) {
        res.error = "Missing required bridge parameters (app_id, system, game_id, save_dir)";
        return res;
    }
    if (!IsSafePathSegment(sys) || !IsSafePathSegment(req.gameId) ||
        (!req.localProfile.empty() && !IsSafePathSegment(req.localProfile))) {
        res.error = "Invalid path segment in bridge parameters";
        return res;
    }

    if (IsAppBlocked(configDir, req.appId)) {
        res.blocked = true;
        res.error = "App blocked in CloudRedirect";
        return res;
    }
    if (!IsAppApproved(configDir, req.appId, sys)) {
        RecordPendingApp(configDir, req.appId, req.appName, sys);
        res.approvalRequired = true;
        res.error = "App not yet approved in CloudRedirect (open CloudRedirect -> Cloud v4 to approve)";
        return res;
    }

    if (!prov || !prov->IsAuthenticated()) {
        res.error = "Cloud provider not authenticated";
        return res;
    }

    std::string cloudProfile = ResolveCloudProfile(prov, sys, req.device.deviceId, req.localProfile);
    if (cloudProfile.empty()) {
        bool staged = SyncEngine::StagePendingProfileSave(
            localV4Root, sys, req.localProfile.empty() ? "default" : req.localProfile,
            req.gameId, req.saveDir);
        res.ok = staged;
        res.stagedInLimbo = staged;
        if (!staged) res.error = "Failed to stage unmapped profile save in limbo";
        return res;
    }
    res.cloudProfile = cloudProfile;

    GameKey key{sys, cloudProfile, req.gameId};
    PushOptions opts;
    opts.device = req.device;
    opts.source = req.appId;
    opts.gameTitle = req.gameTitle;

    PushResult pr = SyncEngine::PushGame(prov, key, req.saveDir, localV4Root, opts);
    res.ok = pr.ok;
    res.guardrailTriggered = pr.guardrailTriggered;
    res.newCn = pr.newCn;
    res.uploadedBlobs = pr.uploadedBlobs;
    res.reusedBlobs = pr.reusedBlobs;
    res.error = pr.error;

    // Close active session & record playtime into activity/<year>.json + stats.json.
    Json::Value sessions = LoadSessionsStore(configDir);
    std::string sessionKey = sys + "/" + cloudProfile + "/" + req.gameId;
    if (sessions.has(sessionKey)) {
        uint64_t startTs = static_cast<uint64_t>(sessions[sessionKey]["start_ts"].integer());
        uint64_t endTs = NowUnixBridge();
        sessions.objVal.erase(sessionKey);
        SaveSessionsStore(configDir, sessions);

        if (startTs > 0 && endTs > startTs) {
            res.sessionSeconds = endTs - startTs;
            ActivitySession act;
            act.gameId = req.gameId;
            act.startTs = startTs;
            act.endTs = endTs;
            act.deviceId = req.device.deviceId;
            act.platform = req.device.platform;
            act.source = req.appId;
            SyncEngine::RecordSession(prov, sys, cloudProfile, localV4Root, act);
        }
    }

    return res;
}

} // namespace CloudRedirectV4
