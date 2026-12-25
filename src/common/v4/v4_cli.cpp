#include "v4_cli.h"
#include "v4_bridge.h"
#include "v4_format.h"
#include "v4_paths.h"
#include "v4_sync_engine.h"

#include "../cloud_provider.h"
#include "../file_util.h"
#include "../json.h"

#ifdef _WIN32
#include <windows.h>
#include <shlobj.h>
#else
#include "xdg.h"
#include <unistd.h>
#endif

#include <algorithm>
#include <cctype>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <sstream>

using namespace CloudRedirectV4;

namespace CloudRedirectV4Cli {

static std::string EscapeJson(const std::string& s) {
    return Json::Stringify(Json::String(s));
}

static std::string MakeError(const std::string& msg, ICloudProvider* prov = nullptr) {
    if (prov && prov->HasAuthFailure()) {
        std::string authErr = prov->LastAuthError();
        std::string detail = msg.empty() ? authErr : msg;
        return "{\"success\":false,\"auth_expired\":true,\"auth_error\":" + EscapeJson(authErr) +
               ",\"error\":" + EscapeJson(detail) + "}";
    }
    return "{\"success\":false,\"error\":" + EscapeJson(msg) + "}";
}

static std::string GetConfigDirV4() {
#ifdef _WIN32
    wchar_t* appDataPath = nullptr;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_RoamingAppData, 0, nullptr, &appDataPath))) {
        int len = WideCharToMultiByte(CP_UTF8, 0, appDataPath, -1, nullptr, 0, nullptr, nullptr);
        std::string result(len > 0 ? len - 1 : 0, '\0');
        WideCharToMultiByte(CP_UTF8, 0, appDataPath, -1, result.data(), len, nullptr, nullptr);
        CoTaskMemFree(appDataPath);
        return result + "\\CloudRedirect\\";
    }
    return {};
#else
    return XdgConfigHome() + "/CloudRedirect/";
#endif
}

static std::string ResolveTokenPathForProvider(const std::string& provider) {
    std::string configDir = GetConfigDirV4();
    if (configDir.empty()) return {};
    std::string configJson;
    std::ifstream f(FileUtil::Utf8ToPath(configDir + "config.json"));
    if (f) {
        std::ostringstream ss;
        ss << f.rdbuf();
        configJson = ss.str();
    }
    return ResolveProviderTokenPath(configDir, configJson, provider);
}

static std::string ResolveActiveProviderFromConfig() {
    std::string configDir = GetConfigDirV4();
    if (configDir.empty()) return "gdrive";
    std::ifstream f(FileUtil::Utf8ToPath(configDir + "config.json"));
    if (!f) return "gdrive";
    std::ostringstream ss;
    ss << f.rdbuf();
    Json::Value cfg = Json::Parse(ss.str());
    if (cfg.type == Json::Type::Object) {
        std::string p = cfg["provider"].str();
        if (!p.empty()) return p;
    }
    return "gdrive";
}

static DeviceInfo GetLocalDeviceInfo() {
    return GetLocalDesktopDevice();
}

static std::unique_ptr<ICloudProvider> OpenProvider(const std::string& provider, std::string& err) {
    std::string tokenPath = ResolveTokenPathForProvider(provider);
    if (tokenPath.empty()) {
        err = "Cannot resolve config/token path for provider: " + provider;
        return nullptr;
    }
    auto prov = CreateCloudProvider(provider);
    if (!prov) {
        err = "Unknown provider: " + provider;
        return nullptr;
    }
    if (!prov->Init(tokenPath) || !prov->IsAuthenticated()) {
        err = "Provider not authenticated: " + provider;
        return nullptr;
    }
    return prov;
}

static const char* FormatKindToStr(CloudFormatKind k) {
    switch (k) {
        case CloudFormatKind::Empty: return "empty";
        case CloudFormatKind::V3: return "v3";
        case CloudFormatKind::V4: return "v4";
        case CloudFormatKind::MigrationInProgress: return "migration_in_progress";
        case CloudFormatKind::NewerUnsupported: return "newer_unsupported";
        case CloudFormatKind::Error: default: return "error";
    }
}

bool DispatchCommand(const std::string& cmd,
                     const std::vector<std::string>& args,
                     std::string& outJson) {
    if (cmd.rfind("v4-", 0) != 0) return false;

    // Combined single-session bootstrap for mobile/desktop UI: detects format and,
    // when v4, loads registry + game catalog in one provider lifecycle (1x init, 1x registry GET).
    if (cmd == "v4-bootstrap" && args.size() >= 1) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }

        auto chk = SyncEngine::DetectCloudFormat(prov.get());
        Json::Value root = Json::Object();
        Json::Value ok; ok.type = Json::Type::Bool; ok.boolVal = (chk.kind != CloudFormatKind::Error);
        root.objVal["success"] = ok;
        root.objVal["kind"] = Json::String(FormatKindToStr(chk.kind));
        root.objVal["version"] = Json::Number(chk.detectedVersion);
        Json::Value accts = Json::Array();
        for (const auto& a : chk.v3AccountIds) accts.arrVal.push_back(Json::String(a));
        root.objVal["v3_accounts"] = std::move(accts);

        if (prov->HasAuthFailure()) {
            Json::Value ae; ae.type = Json::Type::Bool; ae.boolVal = true;
            root.objVal["auth_expired"] = ae;
            root.objVal["auth_error"] = Json::String(prov->LastAuthError());
        }
        if (!chk.error.empty()) {
            root.objVal["error"] = Json::String(chk.error);
        }

        if (chk.kind == CloudFormatKind::V4) {
            Registry reg;
            bool hasReg = SyncEngine::LoadRegistry(prov.get(), reg);
            std::vector<GameCatalogEntry> catalog;
            if (hasReg && !reg.games.empty()) {
                catalog.reserve(reg.games.size());
                for (const auto& [_, entry] : reg.games) {
                    catalog.push_back(entry);
                }
            } else if (!prov->HasAuthFailure()) {
                SyncEngine::ListCatalogGames(prov.get(), catalog, /*forceRescan=*/false);
                if (!hasReg) hasReg = SyncEngine::LoadRegistry(prov.get(), reg);
            }

            if (prov->HasAuthFailure()) {
                Json::Value ae; ae.type = Json::Type::Bool; ae.boolVal = true;
                root.objVal["auth_expired"] = ae;
                root.objVal["auth_error"] = Json::String(prov->LastAuthError());
                Json::Value okFalse; okFalse.type = Json::Type::Bool; okFalse.boolVal = false;
                root.objVal["success"] = okFalse;
                root.objVal["kind"] = Json::String("error");
                root.objVal["error"] = Json::String("Authentication expired: " + prov->LastAuthError());
            } else {
                Json::Value gamesArr = Json::Array();
                for (const auto& entry : catalog) {
                    Json::Value g = Json::Object();
                    g.objVal["system"] = Json::String(entry.system);
                    g.objVal["profile"] = Json::String(entry.profile);
                    g.objVal["game_id"] = Json::String(entry.gameId);
                    g.objVal["cn"] = Json::Number(static_cast<double>(entry.cn));
                    g.objVal["updated_at"] = Json::Number(static_cast<double>(entry.updatedAt));
                    g.objVal["device_name"] = Json::String(entry.deviceName);
                    g.objVal["platform"] = Json::String(entry.platform);
                    g.objVal["title"] = Json::String(entry.title);
                    g.objVal["file_count"] = Json::Number(static_cast<double>(entry.fileCount));
                    gamesArr.arrVal.push_back(std::move(g));
                }
                root.objVal["games"] = std::move(gamesArr);
                if (hasReg) {
                    root.objVal["registry"] = Json::Parse(Format::SerializeRegistry(reg));
                }
            }
        }

        prov->Shutdown();
        outJson = Json::Stringify(root);
        return true;
    }

    if (cmd == "v4-detect-format" && args.size() >= 1) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        auto chk = SyncEngine::DetectCloudFormat(prov.get());
        bool authExpired = prov->HasAuthFailure();
        std::string authErr = prov->LastAuthError();
        prov->Shutdown();

        Json::Value root = Json::Object();
        Json::Value ok; ok.type = Json::Type::Bool; ok.boolVal = (chk.kind != CloudFormatKind::Error && !authExpired);
        root.objVal["success"] = ok;
        root.objVal["kind"] = Json::String(authExpired ? "error" : FormatKindToStr(chk.kind));
        root.objVal["version"] = Json::Number(chk.detectedVersion);
        Json::Value accts = Json::Array();
        for (const auto& a : chk.v3AccountIds) accts.arrVal.push_back(Json::String(a));
        root.objVal["v3_accounts"] = std::move(accts);
        if (authExpired) {
            Json::Value ae; ae.type = Json::Type::Bool; ae.boolVal = true;
            root.objVal["auth_expired"] = ae;
            root.objVal["auth_error"] = Json::String(authErr);
        }
        if (!chk.error.empty()) root.objVal["error"] = Json::String(chk.error);
        outJson = Json::Stringify(root);
        return true;
    }

    if (cmd == "v4-init" && args.size() >= 4) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        DeviceInfo dev{args[1], args[2], args[3], 0};
        bool ok = SyncEngine::InitV4Cloud(prov.get(), dev);
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to initialize v4 cloud root", prov.get());
        prov->Shutdown();
        return true;
    }

    if (cmd == "v4-get-registry" && args.size() >= 1) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        Registry reg;
        bool ok = SyncEngine::LoadRegistry(prov.get(), reg);
        if (!ok) {
            outJson = MakeError("Registry not found", prov.get());
            prov->Shutdown();
            return true;
        }
        prov->Shutdown();
        outJson = "{\"success\":true,\"registry\":" + Format::SerializeRegistry(reg) + "}";
        return true;
    }

    if (cmd == "v4-list-games" && args.size() >= 1) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        bool forceRescan = (args.size() >= 2 && (args[1] == "1" || args[1] == "true" || args[1] == "rescan"));
        std::vector<GameCatalogEntry> catalog;
        SyncEngine::ListCatalogGames(prov.get(), catalog, forceRescan);
        if (prov->HasAuthFailure()) {
            outJson = MakeError("Authentication expired", prov.get());
            prov->Shutdown();
            return true;
        }
        prov->Shutdown();

        Json::Value root = Json::Object();
        Json::Value ok; ok.type = Json::Type::Bool; ok.boolVal = true;
        root.objVal["success"] = ok;
        Json::Value gamesArr = Json::Array();
        for (const auto& entry : catalog) {
            Json::Value g = Json::Object();
            g.objVal["system"] = Json::String(entry.system);
            g.objVal["profile"] = Json::String(entry.profile);
            g.objVal["game_id"] = Json::String(entry.gameId);
            g.objVal["cn"] = Json::Number(static_cast<double>(entry.cn));
            g.objVal["updated_at"] = Json::Number(static_cast<double>(entry.updatedAt));
            g.objVal["device_name"] = Json::String(entry.deviceName);
            g.objVal["platform"] = Json::String(entry.platform);
            g.objVal["title"] = Json::String(entry.title);
            g.objVal["file_count"] = Json::Number(static_cast<double>(entry.fileCount));
            gamesArr.arrVal.push_back(std::move(g));
        }
        root.objVal["games"] = std::move(gamesArr);
        outJson = Json::Stringify(root);
        return true;
    }

    if (cmd == "v4-fetch-state" && args.size() >= 4) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        GameKey key{args[1], args[2], args[3]};
        V4GameState state;
        bool found = SyncEngine::FetchGameState(prov.get(), key, state);
        if (prov->HasAuthFailure()) {
            outJson = MakeError("Authentication expired", prov.get());
            prov->Shutdown();
            return true;
        }
        if (!found) {
            auto exists = prov->CheckExists(Paths::GameState(key));
            if (prov->HasAuthFailure()) {
                outJson = MakeError("Authentication expired", prov.get());
                prov->Shutdown();
                return true;
            }
            prov->Shutdown();
            if (exists == ICloudProvider::ExistsStatus::Missing) {
                outJson = "{\"success\":true,\"found\":false}";
            } else {
                outJson = MakeError("Could not reach cloud provider to read game state");
            }
            return true;
        }
        prov->Shutdown();
        outJson = "{\"success\":true,\"found\":true,\"state\":" + Format::SerializeGameState(state) + "}";
        return true;
    }

    if (cmd == "v4-pull" && args.size() >= 6) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        GameKey key{args[1], args[2], args[3]};
        auto pr = SyncEngine::PullGame(prov.get(), key, args[4], args[5]);
        if (!pr.ok) {
            outJson = MakeError(pr.error, prov.get());
            prov->Shutdown();
            return true;
        }
        prov->Shutdown();
        outJson = "{\"success\":true,\"had_newer\":" + std::string(pr.hadNewer ? "true" : "false") +
                  ",\"cloud_cn\":" + std::to_string(pr.cloudCn) +
                  ",\"downloaded_blobs\":" + std::to_string(pr.downloadedBlobs) +
                  ",\"skipped_unchanged\":" + std::to_string(pr.skippedUnchanged) + "}";
        return true;
    }

    if (cmd == "v4-push" && args.size() >= 10) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        GameKey key{args[1], args[2], args[3]};
        PushOptions opts;
        opts.device = DeviceInfo{args[6], args[7], args[8], 0};
        opts.source = args[9];
        if (args.size() >= 11) opts.note = args[10];
        if (args.size() >= 12) opts.forceBypassGuardrails = (args[11] == "1" || args[11] == "true");
        if (args.size() >= 13) opts.gameTitle = args[12];
        auto pr = SyncEngine::PushGame(prov.get(), key, args[4], args[5], opts);
        bool authExpired = prov->HasAuthFailure();
        std::string authErr = prov->LastAuthError();
        prov->Shutdown();
        if (!pr.ok) {
            outJson = "{\"success\":false,\"guardrail_triggered\":" +
                      std::string(pr.guardrailTriggered ? "true" : "false") +
                      (authExpired ? (",\"auth_expired\":true,\"auth_error\":" + EscapeJson(authErr)) : "") +
                      ",\"error\":" + EscapeJson(pr.error) + "}";
            return true;
        }
        outJson = "{\"success\":true,\"new_cn\":" + std::to_string(pr.newCn) +
                  ",\"uploaded_blobs\":" + std::to_string(pr.uploadedBlobs) +
                  ",\"reused_blobs\":" + std::to_string(pr.reusedBlobs) +
                  ",\"gc_deleted_blobs\":" + std::to_string(pr.gcDeletedBlobs) + "}";
        return true;
    }

    if (cmd == "v4-rollback" && args.size() >= 10) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        GameKey key{args[1], args[2], args[3]};
        uint64_t targetCn = std::strtoull(args[4].c_str(), nullptr, 10);
        PushOptions opts;
        opts.device = DeviceInfo{args[7], args[8], args[9], 0};
        opts.source = "rollback";
        auto pr = SyncEngine::RollbackGame(prov.get(), key, targetCn, args[5], args[6], opts);
        if (!pr.ok) {
            outJson = MakeError(pr.error, prov.get());
            prov->Shutdown();
            return true;
        }
        prov->Shutdown();
        outJson = "{\"success\":true,\"new_cn\":" + std::to_string(pr.newCn) + "}";
        return true;
    }

    if (cmd == "v4-pin-snapshot" && args.size() >= 6) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        GameKey key{args[1], args[2], args[3]};
        uint64_t targetCn = std::strtoull(args[4].c_str(), nullptr, 10);
        bool pinned = (args[5] == "1" || args[5] == "true");
        bool ok = SyncEngine::PinSnapshot(prov.get(), key, targetCn, pinned);
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to pin snapshot", prov.get());
        prov->Shutdown();
        return true;
    }

    if (cmd == "v4-stage-pending-profile" && args.size() >= 5) {
        bool ok = SyncEngine::StagePendingProfileSave(args[0], args[1], args[2], args[3], args[4]);
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to stage pending profile save");
        return true;
    }

    if (cmd == "v4-list-pending-profiles" && args.size() >= 1) {
        auto list = SyncEngine::ListPendingProfiles(args[0]);
        Json::Value root = Json::Object();
        Json::Value ok; ok.type = Json::Type::Bool; ok.boolVal = true;
        root.objVal["success"] = ok;
        Json::Value arr = Json::Array();
        for (const auto& p : list) {
            Json::Value o = Json::Object();
            o.objVal["system"] = Json::String(p.system);
            o.objVal["local_profile_id"] = Json::String(p.localProfileId);
            Json::Value games = Json::Array();
            for (const auto& g : p.gameIds) games.arrVal.push_back(Json::String(g));
            o.objVal["game_ids"] = std::move(games);
            arr.arrVal.push_back(std::move(o));
        }
        root.objVal["pending"] = std::move(arr);
        outJson = Json::Stringify(root);
        return true;
    }

    if (cmd == "v4-assign-pending-profile" && args.size() >= 9) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        PushOptions opts;
        opts.device = DeviceInfo{args[6], args[7], args[8], 0};
        opts.source = "limbo_flush";
        int flushed = 0;
        bool ok = SyncEngine::AssignPendingProfile(prov.get(), args[1], args[2], args[3],
                                                   args[4], args[5], opts, &flushed);
        if (!ok) {
            outJson = MakeError("Failed to assign pending profile", prov.get());
            prov->Shutdown();
            return true;
        }
        prov->Shutdown();
        outJson = "{\"success\":true,\"flushed_games\":" + std::to_string(flushed) + "}";
        return true;
    }

    if (cmd == "v4-rename-profile" && args.size() >= 4) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        Registry reg;
        if (!SyncEngine::LoadRegistry(prov.get(), reg)) {
            outJson = MakeError("Registry not found", prov.get());
            prov->Shutdown();
            return true;
        }
        std::string key = args[1] + "/" + args[2];
        auto it = reg.profiles.find(key);
        if (it == reg.profiles.end()) {
            prov->Shutdown();
            outJson = MakeError("Profile not found: " + key);
            return true;
        }
        it->second.displayName = args[3];
        bool ok = SyncEngine::SaveRegistry(prov.get(), reg);
        if (ok) {
            std::string profJson = Format::SerializeProfileInfo(it->second);
            std::vector<uint8_t> bytes(profJson.begin(), profJson.end());
            prov->Upload(Paths::ProfileMeta(args[1], args[2]), bytes.data(), bytes.size());
        }
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to save renamed profile", prov.get());
        prov->Shutdown();
        return true;
    }

    if (cmd == "v4-record-session" && args.size() >= 10) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        ActivitySession s;
        s.gameId = args[4];
        s.startTs = std::strtoull(args[5].c_str(), nullptr, 10);
        s.endTs = std::strtoull(args[6].c_str(), nullptr, 10);
        s.deviceId = args[7];
        s.platform = args[8];
        s.source = args[9];
        bool ok = SyncEngine::RecordSession(prov.get(), args[1], args[2], args[3], s);
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to record session", prov.get());
        prov->Shutdown();
        return true;
    }

    if (cmd == "v4-get-activity" && args.size() >= 4) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        int year = std::atoi(args[3].c_str());
        std::vector<ActivitySession> sessions;
        SyncEngine::LoadActivityYear(prov.get(), args[1], args[2], year, sessions);
        if (prov->HasAuthFailure()) {
            outJson = MakeError("Authentication expired", prov.get());
            prov->Shutdown();
            return true;
        }
        prov->Shutdown();
        outJson = "{\"success\":true,\"activity\":" + Format::SerializeActivitySessions(sessions) + "}";
        return true;
    }

    if (cmd == "v4-get-stats" && args.size() >= 3) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        std::vector<uint8_t> raw;
        bool found = prov->Download(Paths::ProfileStats(args[1], args[2]), raw) && !raw.empty();
        // Fallback to v3 <profile>/0/stats.json if v4 stats.json isn't present yet
        if (!found && !prov->HasAuthFailure() && args[1] == "steam") {
            found = prov->Download(args[2] + "/0/stats.json", raw) && !raw.empty();
        }
        if (prov->HasAuthFailure()) {
            outJson = MakeError("Authentication expired", prov.get());
            prov->Shutdown();
            return true;
        }
        prov->Shutdown();
        if (!found) {
            outJson = "{\"success\":true,\"found\":false,\"stats\":{}}";
            return true;
        }
        std::string statsText(reinterpret_cast<const char*>(raw.data()), raw.size());
        Json::Value parsed = Json::Parse(statsText);
        if (parsed.type != Json::Type::Object) {
            outJson = "{\"success\":true,\"found\":false,\"stats\":{}}";
            return true;
        }
        outJson = "{\"success\":true,\"found\":true,\"stats\":" + Json::Stringify(parsed) + "}";
        return true;
    }

    if (cmd == "v4-merge-gse-achievements" && args.size() >= 5) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        std::ifstream f(FileUtil::Utf8ToPath(args[4]), std::ios::binary);
        if (!f) { prov->Shutdown(); outJson = MakeError("Cannot read GSE achievements file"); return true; }
        std::ostringstream ss;
        ss << f.rdbuf();
        int newly = 0;
        bool ok = SyncEngine::MergeGseAchievements(prov.get(), {args[1], args[2], args[3]}, ss.str(), &newly);
        prov->Shutdown();
        if (!ok) { outJson = MakeError("Failed to merge GSE achievements"); return true; }
        outJson = "{\"success\":true,\"newly_unlocked\":" + std::to_string(newly) + "}";
        return true;
    }

    if (cmd == "v4-export-gse-achievements" && args.size() >= 5) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        std::string gseJson;
        bool found = SyncEngine::ExportGseAchievements(prov.get(), {args[1], args[2], args[3]}, gseJson);
        prov->Shutdown();
        if (!found || gseJson.empty()) {
            outJson = "{\"success\":true,\"found\":false}";
            return true;
        }
        auto outPath = FileUtil::Utf8ToPath(args[4]);
        std::error_code ec;
        if (outPath.has_parent_path()) std::filesystem::create_directories(outPath.parent_path(), ec);
        std::ofstream of(outPath, std::ios::binary | std::ios::trunc);
        if (!of) { outJson = MakeError("Cannot write exported GSE achievements file"); return true; }
        of.write(gseJson.data(), static_cast<std::streamsize>(gseJson.size()));
        outJson = "{\"success\":true,\"found\":true}";
        return true;
    }

    if (cmd == "v4-migrate-v3" && args.size() >= 5) {
        std::string err;
        auto prov = OpenProvider(args[0], err);
        if (!prov) { outJson = MakeError(err); return true; }
        uint32_t acctId = static_cast<uint32_t>(std::strtoul(args[1].c_str(), nullptr, 10));
        DeviceInfo dev{args[2], args[3], args[4], 0};
        std::string progressFile = (args.size() >= 6) ? args[5] : "";
        std::string pauseFlagFile = (args.size() >= 7) ? args[6] : "";

        auto writeProgress = [&](const std::string& appId, size_t done, size_t total, bool running, bool succeeded = false) {
            if (progressFile.empty()) return;
            int pct = 0;
            if (!running) {
                pct = succeeded ? 100 : (total > 0 ? static_cast<int>((done * 95) / total) : 0);
            } else if (total > 0) {
                pct = static_cast<int>((done * 95) / total);
                if (pct > 95) pct = 95;
            }
            std::string body = "{\"running\":" + std::string(running ? "true" : "false") +
                               ",\"done\":" + std::to_string(done) +
                               ",\"total\":" + std::to_string(total) +
                               ",\"percent\":" + std::to_string(pct) +
                               ",\"current_app\":" + EscapeJson(appId) + "}";
            std::ofstream pf(FileUtil::Utf8ToPath(progressFile), std::ios::binary | std::ios::trunc);
            if (pf) pf.write(body.data(), static_cast<std::streamsize>(body.size()));
        };

        auto shouldPause = [&]() -> bool {
            if (pauseFlagFile.empty()) return false;
            std::error_code ec;
            return std::filesystem::exists(FileUtil::Utf8ToPath(pauseFlagFile), ec);
        };

        writeProgress("", 0, 0, true);
        MigrationState st;
        bool ok = SyncEngine::MigrateV3ToV4(
            prov.get(), acctId, dev, &st,
            [&](const std::string& appId, size_t done, size_t total) {
                writeProgress(appId, done, total, true);
            },
            shouldPause);
        bool wasPaused = shouldPause();
        size_t finalTotal = st.completedAppIds.size() + st.pendingAppIds.size();
        writeProgress("", st.completedAppIds.size(), finalTotal, false, ok);
        prov->Shutdown();
        outJson = "{\"success\":" + std::string(ok ? "true" : "false") +
                  ",\"paused\":" + std::string(wasPaused ? "true" : "false") +
                  ",\"migration\":" + Format::SerializeMigrationState(st) + "}";
        return true;
    }

    // --- Generic Desktop Bridge (Longshot, Eden PC, RetroArch, etc.) ---
    if (cmd == "v4-bridge-list-apps") {
        std::string configDir = GetConfigDirV4();
        auto lists = DesktopBridge::ListApps(configDir);
        auto serializeList = [](const std::vector<BridgeAppRecord>& recs) {
            Json::Value arr = Json::Array();
            for (const auto& r : recs) {
                Json::Value o = Json::Object();
                o.objVal["app_id"] = Json::String(r.appId);
                o.objVal["app_name"] = Json::String(r.appName);
                o.objVal["system"] = Json::String(r.system);
                o.objVal["timestamp"] = Json::Number(static_cast<double>(r.timestamp));
                arr.arrVal.push_back(std::move(o));
            }
            return arr;
        };
        Json::Value root = Json::Object();
        Json::Value ok; ok.type = Json::Type::Bool; ok.boolVal = true;
        root.objVal["success"] = ok;
        root.objVal["approved"] = serializeList(lists.approved);
        root.objVal["pending"] = serializeList(lists.pending);
        root.objVal["blocked"] = serializeList(lists.blocked);
        outJson = Json::Stringify(root);
        return true;
    }

    if (cmd == "v4-bridge-approve-app" && args.size() >= 1) {
        std::string configDir = GetConfigDirV4();
        std::string appName = args.size() >= 2 ? args[1] : "";
        std::string allowedSys = args.size() >= 3 ? args[2] : "*";
        bool ok = DesktopBridge::ApproveApp(configDir, args[0], appName, allowedSys);
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to approve app");
        return true;
    }

    if (cmd == "v4-bridge-block-app" && args.size() >= 1) {
        std::string configDir = GetConfigDirV4();
        std::string appName = args.size() >= 2 ? args[1] : "";
        bool ok = DesktopBridge::BlockApp(configDir, args[0], appName);
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to block app");
        return true;
    }

    if (cmd == "v4-bridge-revoke-app" && args.size() >= 1) {
        std::string configDir = GetConfigDirV4();
        bool ok = DesktopBridge::RevokeApp(configDir, args[0]);
        outJson = ok ? "{\"success\":true}" : MakeError("Failed to revoke app");
        return true;
    }

    if (cmd == "v4-bridge-pre-launch" && args.size() >= 6) {
        std::string configDir = GetConfigDirV4();
        std::string localV4Root = configDir + "v4_storage";
        std::string provider = ResolveActiveProviderFromConfig();

        BridgeRequest req;
        req.appId = args[0];
        req.appName = args[1];
        req.system = args[2];
        req.localProfile = args[3];
        req.gameId = args[4];
        req.saveDir = args[5];
        if (args.size() >= 7) req.gameTitle = args[6];
        req.device = GetLocalDeviceInfo();

        // Check approval before opening network provider so unapproved callers return instantly.
        if (DesktopBridge::IsAppBlocked(configDir, req.appId)) {
            outJson = "{\"success\":false,\"blocked\":true,\"error\":\"App blocked in CloudRedirect\"}";
            return true;
        }
        if (!DesktopBridge::IsAppApproved(configDir, req.appId, req.system)) {
            DesktopBridge::RecordPendingApp(configDir, req.appId, req.appName, req.system);
            outJson = "{\"success\":false,\"approval_required\":true,\"error\":\"App not yet approved in CloudRedirect\"}";
            return true;
        }

        std::string err;
        auto prov = OpenProvider(provider, err);
        if (!prov) { outJson = MakeError(err); return true; }
        auto br = DesktopBridge::PreLaunch(prov.get(), configDir, localV4Root, req);
        prov->Shutdown();

        Json::Value root = Json::Object();
        Json::Value b; b.type = Json::Type::Bool;
        b.boolVal = br.ok; root.objVal["success"] = b;
        b.boolVal = br.approvalRequired; root.objVal["approval_required"] = b;
        b.boolVal = br.blocked; root.objVal["blocked"] = b;
        b.boolVal = br.profileUnmapped; root.objVal["profile_unmapped"] = b;
        b.boolVal = br.hadNewer; root.objVal["had_newer"] = b;
        root.objVal["cloud_cn"] = Json::Number(static_cast<double>(br.cloudCn));
        root.objVal["downloaded_blobs"] = Json::Number(br.downloadedBlobs);
        root.objVal["skipped_unchanged"] = Json::Number(br.skippedUnchanged);
        if (!br.cloudProfile.empty()) root.objVal["cloud_profile"] = Json::String(br.cloudProfile);
        if (!br.error.empty()) root.objVal["error"] = Json::String(br.error);
        outJson = Json::Stringify(root);
        return true;
    }

    if (cmd == "v4-bridge-post-exit" && args.size() >= 6) {
        std::string configDir = GetConfigDirV4();
        std::string localV4Root = configDir + "v4_storage";
        std::string provider = ResolveActiveProviderFromConfig();

        BridgeRequest req;
        req.appId = args[0];
        req.appName = args[1];
        req.system = args[2];
        req.localProfile = args[3];
        req.gameId = args[4];
        req.saveDir = args[5];
        if (args.size() >= 7) req.gameTitle = args[6];
        req.device = GetLocalDeviceInfo();

        if (DesktopBridge::IsAppBlocked(configDir, req.appId)) {
            outJson = "{\"success\":false,\"blocked\":true,\"error\":\"App blocked in CloudRedirect\"}";
            return true;
        }
        if (!DesktopBridge::IsAppApproved(configDir, req.appId, req.system)) {
            DesktopBridge::RecordPendingApp(configDir, req.appId, req.appName, req.system);
            outJson = "{\"success\":false,\"approval_required\":true,\"error\":\"App not yet approved in CloudRedirect\"}";
            return true;
        }

        std::string err;
        auto prov = OpenProvider(provider, err);
        if (!prov) { outJson = MakeError(err); return true; }
        auto br = DesktopBridge::PostExit(prov.get(), configDir, localV4Root, req);
        prov->Shutdown();

        Json::Value root = Json::Object();
        Json::Value b; b.type = Json::Type::Bool;
        b.boolVal = br.ok; root.objVal["success"] = b;
        b.boolVal = br.approvalRequired; root.objVal["approval_required"] = b;
        b.boolVal = br.blocked; root.objVal["blocked"] = b;
        b.boolVal = br.stagedInLimbo; root.objVal["staged_in_limbo"] = b;
        b.boolVal = br.guardrailTriggered; root.objVal["guardrail_triggered"] = b;
        root.objVal["new_cn"] = Json::Number(static_cast<double>(br.newCn));
        root.objVal["uploaded_blobs"] = Json::Number(br.uploadedBlobs);
        root.objVal["reused_blobs"] = Json::Number(br.reusedBlobs);
        root.objVal["session_seconds"] = Json::Number(static_cast<double>(br.sessionSeconds));
        if (!br.cloudProfile.empty()) root.objVal["cloud_profile"] = Json::String(br.cloudProfile);
        if (!br.error.empty()) root.objVal["error"] = Json::String(br.error);
        outJson = Json::Stringify(root);
        return true;
    }

    outJson = MakeError("Unknown v4 command or missing arguments: " + cmd);
    return true;
}

} // namespace CloudRedirectV4Cli
