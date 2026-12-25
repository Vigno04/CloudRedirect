#include "v4/v4_bridge.h"
#include "v4/v4_format.h"
#include "v4/v4_paths.h"
#include "v4/v4_sync_engine.h"
#include "local_disk_provider.h"

#include <cstdio>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

namespace fs = std::filesystem;
using namespace CloudRedirectV4;

static int g_failures = 0;

#define CHECK(cond)                                                        \
    do {                                                                   \
        if (!(cond)) {                                                     \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);    \
            ++g_failures;                                                  \
        }                                                                  \
    } while (0)

static void WriteText(const fs::path& p, const std::string& content) {
    fs::create_directories(p.parent_path());
    std::ofstream f(p, std::ios::binary | std::ios::trunc);
    f.write(content.data(), static_cast<std::streamsize>(content.size()));
}

static std::string ReadText(const fs::path& p) {
    std::ifstream f(p, std::ios::binary);
    return std::string((std::istreambuf_iterator<char>(f)),
                       std::istreambuf_iterator<char>());
}

int main() {
    fs::path root = fs::temp_directory_path() / "cr_v4_engine_tests";
    std::error_code ec;
    fs::remove_all(root, ec);
    fs::create_directories(root);

    fs::path cloudDir = root / "cloud";
    fs::path localRoot = root / "local_v4";
    fs::create_directories(cloudDir);
    fs::create_directories(localRoot);

    LocalDiskProvider prov;
    CHECK(prov.Init(cloudDir.string()));
    CHECK(prov.IsAuthenticated());

    // 1. Path safety & repeated-prefix detection
    CHECK(Paths::IsSafeRelativePath("SaveGames/SaveData_0.sav"));
    CHECK(!Paths::IsSafeRelativePath("../evil.sav"));
    CHECK(!Paths::IsSafeRelativePath("/abs/path.sav"));
    CHECK(!Paths::IsSafeRelativePath("C:/win/path.sav"));
    CHECK(!Paths::IsSafeRelativePath("A/B/C/A/B/C/file.sav"));

    // 2. Empty cloud detection + v4 init
    {
        auto chk = SyncEngine::DetectCloudFormat(&prov);
        CHECK(chk.kind == CloudFormatKind::Empty);

        DeviceInfo dev{"pc-main", "Gaming PC", "windows", 0};
        CHECK(SyncEngine::InitV4Cloud(&prov, dev));

        auto chk2 = SyncEngine::DetectCloudFormat(&prov);
        CHECK(chk2.kind == CloudFormatKind::V4);
        CHECK(chk2.detectedVersion == 4);
        CHECK(fs::exists(cloudDir / "FORMAT_VERSION.txt"));
        CHECK(fs::exists(cloudDir / "README.txt"));
        CHECK(fs::exists(cloudDir / "registry.json"));
    }

    // 3. Push + flat CAS + compression + SHA-incremental Pull + Git-style Rollback + Pin + Retention GC
    {
        GameKey key{"switch", "main", "0100F2C0115B6000"};
        fs::path pcSaveDir = root / "pc_saves";
        fs::path androidSaveDir = root / "android_saves";

        // Highly compressible save content (repeating pattern)
        std::string bigV1(4096, 'A');
        std::string sysV1(1024, 'S');
        WriteText(pcSaveDir / "slot0.sav", bigV1);
        WriteText(pcSaveDir / "system.sav", sysV1);

        PushOptions opts;
        opts.device = {"pc-main", "Gaming PC", "windows", 0};
        opts.source = "eden";
        opts.gameTitle = "Zelda TOTK";
        opts.retentionCount = 2; // small retention to test GC

        auto p1 = SyncEngine::PushGame(&prov, key, pcSaveDir.string(), localRoot.string(), opts);
        CHECK(p1.ok);
        CHECK(p1.newCn == 1);
        CHECK(p1.uploadedBlobs == 2);

        // Pin snapshot 1 so GC must preserve it even when CN > 3
        CHECK(SyncEngine::PinSnapshot(&prov, key, 1, true));

        // Pull to Android -> downloads both files
        auto pull1 = SyncEngine::PullGame(&prov, key, androidSaveDir.string(), localRoot.string());
        CHECK(pull1.ok);
        CHECK(pull1.cloudCn == 1);
        CHECK(pull1.downloadedBlobs == 2);
        CHECK(pull1.skippedUnchanged == 0);
        CHECK(ReadText(androidSaveDir / "slot0.sav") == bigV1);

        // Second pull with no changes -> 0 downloaded, 2 skipped!
        auto pull2 = SyncEngine::PullGame(&prov, key, androidSaveDir.string(), localRoot.string());
        CHECK(pull2.ok);
        CHECK(pull2.downloadedBlobs == 0);
        CHECK(pull2.skippedUnchanged == 2);

        // Modify only slot0.sav -> push CN=2 (reuses system.sav!)
        std::string bigV2(4096, 'B');
        WriteText(pcSaveDir / "slot0.sav", bigV2);
        auto p2 = SyncEngine::PushGame(&prov, key, pcSaveDir.string(), localRoot.string(), opts);
        CHECK(p2.ok);
        CHECK(p2.newCn == 2);
        CHECK(p2.uploadedBlobs == 1);
        CHECK(p2.reusedBlobs == 1);

        // Android pulls CN=2 -> only 1 blob downloaded, 1 skipped!
        auto pull3 = SyncEngine::PullGame(&prov, key, androidSaveDir.string(), localRoot.string());
        CHECK(pull3.ok);
        CHECK(pull3.cloudCn == 2);
        CHECK(pull3.downloadedBlobs == 1);
        CHECK(pull3.skippedUnchanged == 1);
        CHECK(ReadText(androidSaveDir / "slot0.sav") == bigV2);

        // Guardrail test: 0-byte overwrite must be blocked!
        WriteText(pcSaveDir / "slot0.sav", "");
        auto pBad = SyncEngine::PushGame(&prov, key, pcSaveDir.string(), localRoot.string(), opts);
        CHECK(!pBad.ok);
        CHECK(pBad.guardrailTriggered);

        // Push CN=3 and CN=4 so unpinned CN=2 gets GC'd while pinned CN=1 survives!
        WriteText(pcSaveDir / "slot0.sav", std::string(4096, 'C'));
        auto p3 = SyncEngine::PushGame(&prov, key, pcSaveDir.string(), localRoot.string(), opts);
        CHECK(p3.ok && p3.newCn == 3);

        WriteText(pcSaveDir / "slot0.sav", std::string(4096, 'D'));
        auto p4 = SyncEngine::PushGame(&prov, key, pcSaveDir.string(), localRoot.string(), opts);
        CHECK(p4.ok && p4.newCn == 4);
        CHECK(p4.gcDeletedBlobs >= 1); // CN=2's unique blob was GC'd

        // Local snapshot cache: retained/pinned snapshots remain cached locally, GC'd CN=2 removed
        CHECK(fs::exists(localRoot / Paths::SnapshotFile(key, 1)));
        CHECK(!fs::exists(localRoot / Paths::SnapshotFile(key, 2)));
        CHECK(fs::exists(localRoot / Paths::SnapshotFile(key, 3)));
        CHECK(fs::exists(localRoot / Paths::SnapshotFile(key, 4)));

        // Non-destructive rollback to pinned CN=1 -> restores bigV1 and creates CN=5!
        auto rb = SyncEngine::RollbackGame(&prov, key, 1, androidSaveDir.string(), localRoot.string(), opts);
        CHECK(rb.ok);
        CHECK(rb.newCn == 5);
        CHECK(ReadText(androidSaveDir / "slot0.sav") == bigV1);
    }

    // 4. Eden Profile Limbo + Notification Assignment + Flush
    {
        fs::path edenNewSave = root / "eden_new_profile_save";
        WriteText(edenNewSave / "progress.sav", std::string(512, 'Z'));

        CHECK(SyncEngine::StagePendingProfileSave(
            localRoot.string(), "switch", "BBBB2222333344445555666677778888",
            "0100ABCDEF000000", edenNewSave.string()));

        auto pending = SyncEngine::ListPendingProfiles(localRoot.string());
        CHECK(pending.size() == 1);
        CHECK(pending[0].system == "switch");
        CHECK(pending[0].localProfileId == "BBBB2222333344445555666677778888");
        CHECK(pending[0].gameIds.size() == 1);

        PushOptions opts;
        opts.device = {"pixel-9", "Pixel 9", "android", 0};
        opts.source = "eden";
        int flushed = 0;
        CHECK(SyncEngine::AssignPendingProfile(
            &prov, localRoot.string(), "switch",
            "BBBB2222333344445555666677778888", "main", "Main Profile",
            opts, &flushed));
        CHECK(flushed == 1);
        CHECK(SyncEngine::ListPendingProfiles(localRoot.string()).empty());

        // Verify mapping resolves on subsequent launches
        Registry reg;
        CHECK(SyncEngine::LoadRegistry(&prov, reg));
        CHECK(SyncEngine::ResolveLocalProfile(
                  reg, "switch", "pixel-9", "BBBB2222333344445555666677778888") == "main");
    }

    // 5. Activity / Playtime session log for charts & heatmaps
    {
        ActivitySession s1{"0100F2C0115B6000", 1796320000, 1796323600, "pixel-9", "android", "eden"};
        CHECK(SyncEngine::RecordSession(&prov, "switch", "main", localRoot.string(), s1));
        // Duplicate session is deduplicated
        CHECK(SyncEngine::RecordSession(&prov, "switch", "main", localRoot.string(), s1));

        std::vector<ActivitySession> loaded;
        CHECK(SyncEngine::LoadActivityYear(&prov, "switch", "main", 2026, loaded));
        CHECK(loaded.size() == 1);
        CHECK(loaded[0].gameId == "0100F2C0115B6000");
        CHECK(loaded[0].platform == "android");
    }

    // 6. V3 Detection & Resumable Non-Destructive V3 -> V4 Migration
    {
        fs::path v3Cloud = root / "cloud_v3";
        fs::create_directories(v3Cloud);
        LocalDiskProvider v3Prov;
        CHECK(v3Prov.Init(v3Cloud.string()));

        // Seed a legacy v3 Steam app (account 342344800, app 2893570)
        std::string dqSave(2048, 'Q');
        WriteText(v3Cloud / "342344800" / "2893570" / "blobs" / "SaveGames" / "SaveData_0.sav" / "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef", dqSave);
        WriteText(v3Cloud / "342344800" / "2893570" / "state.cloudredirect",
                  "{\"cn\":29,\"files\":{\"SaveGames/SaveData_0.sav\":{\"sha\":\"deadbeefdeadbeefdeadbeefdeadbeefdeadbeef\",\"size\":2048,\"ts\":1796300000}}}");

        auto chk = SyncEngine::DetectCloudFormat(&v3Prov);
        CHECK(chk.kind == CloudFormatKind::V3);
        CHECK(chk.v3AccountIds.size() == 1 && chk.v3AccountIds[0] == "342344800");

        DeviceInfo dev{"pc-main", "Gaming PC", "windows", 0};
        MigrationState ms;
        CHECK(SyncEngine::MigrateV3ToV4(&v3Prov, 342344800, dev, &ms));
        CHECK(ms.completedAppIds.size() == 1);
        CHECK(ms.failedAppIds.empty());

        // Cloud is now v4, v3 files still intact, and migrated game pulls cleanly!
        auto chkAfter = SyncEngine::DetectCloudFormat(&v3Prov);
        CHECK(chkAfter.kind == CloudFormatKind::V4);
        CHECK(fs::exists(v3Cloud / "342344800" / "2893570" / "state.cloudredirect"));

        fs::path pullV4Dir = root / "pulled_v4_dq";
        auto pr = SyncEngine::PullGame(&v3Prov, {"steam", "342344800", "2893570"}, pullV4Dir.string(), localRoot.string());
        CHECK(pr.ok);
        CHECK(pr.cloudCn == 29);
        CHECK(ReadText(pullV4Dir / "SaveGames" / "SaveData_0.sav") == dqSave);

        // Catalog in registry.json was populated by migration (1-GET fast path)
        std::vector<GameCatalogEntry> cat;
        CHECK(SyncEngine::ListCatalogGames(&v3Prov, cat));
        CHECK(cat.size() == 1);
        CHECK(cat[0].gameId == "2893570");
        CHECK(cat[0].cn == 29);
    }

    // 7. Resumable V3 -> V4 Migration with Pause + Empty v3 App Folder
    {
        fs::path v3Cloud2 = root / "cloud_v3_resume";
        fs::create_directories(v3Cloud2);
        LocalDiskProvider v3Prov2;
        CHECK(v3Prov2.Init(v3Cloud2.string()));

        // Seed 2 valid v3 apps + 1 empty v3 folder (no state.cloudredirect)
        WriteText(v3Cloud2 / "999" / "1001" / "blobs" / "a.sav" / "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "save1001");
        WriteText(v3Cloud2 / "999" / "1001" / "state.cloudredirect",
                  "{\"cn\":1,\"files\":{\"a.sav\":{\"sha\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"size\":8,\"ts\":1}}}");
        WriteText(v3Cloud2 / "999" / "1002" / "blobs" / "b.sav" / "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "save1002");
        WriteText(v3Cloud2 / "999" / "1002" / "state.cloudredirect",
                  "{\"cn\":2,\"files\":{\"b.sav\":{\"sha\":\"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\",\"size\":8,\"ts\":2}}}");
        WriteText(v3Cloud2 / "999" / "1003" / "other.txt", "no_saves"); // folder without state.cloudredirect

        DeviceInfo dev{"pc-main", "Gaming PC", "windows", 0};
        MigrationState ms1;
        int seen = 0;
        // Pause after 1st app
        bool ok1 = SyncEngine::MigrateV3ToV4(
            &v3Prov2, 999, dev, &ms1,
            [&](const std::string&, size_t, size_t) { ++seen; },
            [&]() { return seen >= 1; });
        CHECK(!ok1);
        CHECK(ms1.completedAppIds.size() == 1);
        CHECK(ms1.pendingAppIds.size() == 2);
        CHECK(SyncEngine::DetectCloudFormat(&v3Prov2).kind == CloudFormatKind::MigrationInProgress);

        // Resume and finish all remaining apps (including empty folder 1003)
        MigrationState ms2;
        bool ok2 = SyncEngine::MigrateV3ToV4(&v3Prov2, 999, dev, &ms2);
        CHECK(ok2);
        CHECK(ms2.completedAppIds.size() == 3);
        CHECK(ms2.failedAppIds.empty());
        CHECK(SyncEngine::DetectCloudFormat(&v3Prov2).kind == CloudFormatKind::V4);
    }

    // 8. Two-Phase Staging Pull & Pre-Pull Local Backup Rotation (max 3)
    {
        GameKey bkKey{"steam", "777", "5555"};
        fs::path srcDir = root / "bk_src";
        fs::path dstDir = root / "bk_dst";
        fs::path bkV4Root = root / "bk_v4root";
        PushOptions opts;
        opts.device = {"pc-1", "PC", "windows", 0};
        opts.source = "steam";

        // Initial local save before pull
        WriteText(dstDir / "slot.sav", "original_local_v0");

        // Push 4 versions and pull each -> should create backups and rotate to max 3
        for (int i = 1; i <= 4; ++i) {
            WriteText(srcDir / "slot.sav", "cloud_version_" + std::to_string(i));
            auto pushR = SyncEngine::PushGame(&prov, bkKey, srcDir.string(), bkV4Root.string(), opts);
            CHECK(pushR.ok);
            auto pullR = SyncEngine::PullGame(&prov, bkKey, dstDir.string(), bkV4Root.string());
            CHECK(pullR.ok);
            CHECK(ReadText(dstDir / "slot.sav") == "cloud_version_" + std::to_string(i));
        }

        fs::path backupParent = bkV4Root / "backups" / "steam" / "777" / "5555";
        size_t backupCount = 0;
        for (const auto& entry : fs::directory_iterator(backupParent)) {
            if (entry.is_directory()) ++backupCount;
        }
        CHECK(backupCount == 3);

        // Corrupt the latest blob on cloud -> two-phase staging pull MUST fail without touching dstDir!
        V4GameState st;
        CHECK(SyncEngine::FetchGameState(&prov, bkKey, st));
        const auto& entry = st.files.at("slot.sav");
        std::string blobRel = Paths::BlobFile(bkKey, entry.sha256, entry.compressed);
        WriteText(cloudDir / blobRel, "CORRUPTED_BYTES");
        WriteText(dstDir / "slot.sav", "good_local_save_intact");

        auto badPull = SyncEngine::PullGame(&prov, bkKey, dstDir.string(), bkV4Root.string());
        CHECK(!badPull.ok);
        CHECK(ReadText(dstDir / "slot.sav") == "good_local_save_intact");
    }

    // 9. Bidirectional GSE achievements.json BitwiseOr merge & export
    {
        GameKey achKey{"steam", "777", "292030"};
        int newly1 = 0;
        std::string gse1 = "{\"ACH_FIRST_BLOOD\":{\"earned\":true,\"earned_time\":1796300100},\"ACH_LOCKED\":{\"earned\":false,\"earned_time\":0}}";
        CHECK(SyncEngine::MergeGseAchievements(&prov, achKey, gse1, &newly1));
        CHECK(newly1 == 1);

        // Second merge with ACH_FIRST_BLOOD false must NOT un-earn it (BitwiseOr) and adds ACH_MASTER
        int newly2 = 0;
        std::string gse2 = "{\"ACH_FIRST_BLOOD\":{\"earned\":false,\"earned_time\":0},\"ACH_MASTER\":{\"earned\":true,\"earned_time\":1796300200}}";
        CHECK(SyncEngine::MergeGseAchievements(&prov, achKey, gse2, &newly2));
        CHECK(newly2 == 1);

        std::string exported;
        CHECK(SyncEngine::ExportGseAchievements(&prov, achKey, exported));
        CHECK(exported.find("ACH_FIRST_BLOOD") != std::string::npos);
        CHECK(exported.find("ACH_MASTER") != std::string::npos);
        CHECK(exported.find("ACH_LOCKED") == std::string::npos);
    }

    // 10. Generic Desktop Bridge (approval gate, limbo, pull/push, automatic session tracking, block)
    {
        fs::path bridgeCfg = root / "bridge_cfg";
        fs::path bridgeV4 = root / "bridge_v4";
        fs::path longshotSave = root / "longshot_save";
        WriteText(longshotSave / "slot0.sav", "longshot_initial_save");

        BridgeRequest req;
        req.appId = "dev.magicbean.longshot";
        req.appName = "Longshot Launcher";
        req.system = "longshot";
        req.localProfile = "user-0001";
        req.gameId = "0400486024DEC000";
        req.saveDir = longshotSave.string();
        req.gameTitle = "Ocarina Native";
        req.device = {"win-testpc", "TestPC", "windows", 0};

        // First call before approval -> rejected with approvalRequired and added to pending
        auto pre0 = DesktopBridge::PreLaunch(&prov, bridgeCfg.string(), bridgeV4.string(), req);
        CHECK(!pre0.ok);
        CHECK(pre0.approvalRequired);
        auto lists0 = DesktopBridge::ListApps(bridgeCfg.string());
        CHECK(lists0.pending.size() == 1);
        CHECK(lists0.pending[0].appId == "dev.magicbean.longshot");

        // User approves the app
        CHECK(DesktopBridge::ApproveApp(bridgeCfg.string(), req.appId, req.appName, "*"));
        auto lists1 = DesktopBridge::ListApps(bridgeCfg.string());
        CHECK(lists1.pending.empty());
        CHECK(lists1.approved.size() == 1);

        // Profile not yet mapped -> PreLaunch reports profileUnmapped, PostExit parks in Limbo
        auto pre1 = DesktopBridge::PreLaunch(&prov, bridgeCfg.string(), bridgeV4.string(), req);
        CHECK(pre1.ok);
        CHECK(pre1.profileUnmapped);

        auto postLimbo = DesktopBridge::PostExit(&prov, bridgeCfg.string(), bridgeV4.string(), req);
        CHECK(postLimbo.ok);
        CHECK(postLimbo.stagedInLimbo);

        // Assign pending profile -> flushes limbo to cloudProfile "main"
        PushOptions flushOpts;
        flushOpts.device = req.device;
        flushOpts.source = "limbo_flush";
        int flushed = 0;
        CHECK(SyncEngine::AssignPendingProfile(&prov, bridgeV4.string(), "longshot", "user-0001",
                                               "main", "Main", flushOpts, &flushed));
        CHECK(flushed == 1);

        // Now PreLaunch pulls into a fresh folder and starts session; PostExit pushes updated save
        fs::path longshotSave2 = root / "longshot_save_2";
        req.saveDir = longshotSave2.string();
        auto pre2 = DesktopBridge::PreLaunch(&prov, bridgeCfg.string(), bridgeV4.string(), req);
        CHECK(pre2.ok);
        CHECK(!pre2.profileUnmapped);
        CHECK(pre2.cloudProfile == "main");
        CHECK(ReadText(longshotSave2 / "slot0.sav") == "longshot_initial_save");

        WriteText(longshotSave2 / "slot0.sav", "longshot_updated_save");
        auto post2 = DesktopBridge::PostExit(&prov, bridgeCfg.string(), bridgeV4.string(), req);
        CHECK(post2.ok);
        CHECK(post2.newCn == 2);

        // Blocking the app rejects subsequent calls
        CHECK(DesktopBridge::BlockApp(bridgeCfg.string(), req.appId, req.appName));
        auto preBlocked = DesktopBridge::PreLaunch(&prov, bridgeCfg.string(), bridgeV4.string(), req);
        CHECK(!preBlocked.ok);
        CHECK(preBlocked.blocked);
    }

    // 8. DetectCloudFormat must NEVER misreport auth failure or network error as Empty!
    {
        class FailingMockProvider final : public ICloudProvider {
        public:
            bool authFailed = false;
            std::string authErr;
            ExistsStatus existsMode = ExistsStatus::Error;

            const char* Name() const override { return "MockFail"; }
            bool Init(const std::string&) override { return true; }
            void Shutdown() override {}
            bool IsAuthenticated() const override { return true; }
            bool HasAuthFailure() const override { return authFailed; }
            std::string LastAuthError() const override { return authErr; }
            bool Upload(const std::string&, const uint8_t*, size_t) override { return false; }
            bool Download(const std::string&, std::vector<uint8_t>&) override { return false; }
            bool Remove(const std::string&) override { return false; }
            ExistsStatus CheckExists(const std::string&) override { return existsMode; }
            std::vector<FileInfo> List(const std::string&) override { return {}; }
        };

        FailingMockProvider authProv;
        authProv.authFailed = true;
        authProv.authErr = "invalid_grant: Token has been expired or revoked.";
        auto chkAuth = SyncEngine::DetectCloudFormat(&authProv);
        CHECK(chkAuth.kind == CloudFormatKind::Error);
        CHECK(chkAuth.error.find("auth_expired") != std::string::npos);

        FailingMockProvider netProv;
        netProv.authFailed = false;
        netProv.existsMode = ICloudProvider::ExistsStatus::Error;
        auto chkNet = SyncEngine::DetectCloudFormat(&netProv);
        CHECK(chkNet.kind == CloudFormatKind::Error);
    }

    fs::remove_all(root, ec);

    if (g_failures == 0) {
        std::printf("v4_engine_tests: all tests passed\n");
        return 0;
    }
    std::printf("v4_engine_tests: %d failure(s)\n", g_failures);
    return 1;
}
