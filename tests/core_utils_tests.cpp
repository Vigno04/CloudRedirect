#include "xml_util.h"
#include "json.h"
#include "stats_merge.h"
#include "autocloud_scan.h"
#include "cloud_quota_policy.h"
#include "v4/v4_paths.h"
#include "v4/v4_format.h"
#include "v4/v4_types.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <limits>
#include <string>
#include <vector>

namespace fs = std::filesystem;

static int g_failures = 0;

#define CHECK(cond)                                                        \
    do {                                                                   \
        if (!(cond)) {                                                     \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);    \
            ++g_failures;                                                  \
        }                                                                  \
    } while (0)

// ── Synthetic v41 (0x07564429) appinfo.vdf builder for AutoCloudScan tests ─

namespace {

void AppendU32(std::vector<uint8_t>& buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

void AppendCStr(std::vector<uint8_t>& buf, const std::string& s) {
    buf.insert(buf.end(), s.begin(), s.end());
    buf.push_back(0);
}

struct StrTable {
    std::vector<std::string> strings;
    uint32_t intern(const std::string& s) {
        for (size_t i = 0; i < strings.size(); ++i) {
            if (strings[i] == s) return static_cast<uint32_t>(i);
        }
        strings.push_back(s);
        return static_cast<uint32_t>(strings.size() - 1);
    }
};

void KvBeginObj(std::vector<uint8_t>& kv, StrTable& st, const std::string& key) {
    kv.push_back(0x00);
    AppendU32(kv, st.intern(key));
}
void KvStr(std::vector<uint8_t>& kv, StrTable& st, const std::string& key, const std::string& val) {
    kv.push_back(0x01);
    AppendU32(kv, st.intern(key));
    AppendCStr(kv, val);
}
void KvInt(std::vector<uint8_t>& kv, StrTable& st, const std::string& key, int32_t val) {
    kv.push_back(0x02);
    AppendU32(kv, st.intern(key));
    AppendU32(kv, static_cast<uint32_t>(val));
}
void KvEndObj(std::vector<uint8_t>& kv) {
    kv.push_back(0x08);
}

void WriteSyntheticAppInfoVdf(const fs::path& path, uint32_t appId, const std::string& gameName) {
    StrTable st;
    std::vector<uint8_t> kv;
    KvBeginObj(kv, st, "appinfo");
        KvBeginObj(kv, st, "common");
            KvStr(kv, st, "name", gameName);
        KvEndObj(kv);
        KvBeginObj(kv, st, "ufs");
            KvBeginObj(kv, st, "savefiles");
                KvBeginObj(kv, st, "0");
                    KvStr(kv, st, "root", "WinAppDataLocal");
                    KvStr(kv, st, "path", "TestGame/Saves");
                    KvStr(kv, st, "pattern", "*.sav");
                    KvInt(kv, st, "recursive", 1);
                KvEndObj(kv);
            KvEndObj(kv);
            KvBeginObj(kv, st, "rootoverrides");
                KvBeginObj(kv, st, "0");
                    KvStr(kv, st, "root", "WinAppDataLocal");
                    KvStr(kv, st, "os", "Linux");
                    KvStr(kv, st, "oscompare", "=");
                    KvStr(kv, st, "useinstead", "LinuxXdgDataHome");
                    KvStr(kv, st, "addpath", "testgame");
                KvEndObj(kv);
            KvEndObj(kv);
        KvEndObj(kv);
    KvEndObj(kv);
    KvEndObj(kv); // root terminator

    std::vector<uint8_t> file;
    // Header: magic, universe, stringOffset (64-bit placeholder)
    AppendU32(file, 0x07564429u);
    AppendU32(file, 1u);
    AppendU32(file, 0u);
    AppendU32(file, 0u);

    // One app record: appId, size = 60 + kv.size(), 60 zero bytes, kv
    AppendU32(file, appId);
    AppendU32(file, static_cast<uint32_t>(60 + kv.size()));
    file.insert(file.end(), 60, 0);
    file.insert(file.end(), kv.begin(), kv.end());

    // Record list terminator (appId == 0)
    AppendU32(file, 0u);

    // Patch stringOffset
    uint64_t stringOff = file.size();
    uint32_t lo = static_cast<uint32_t>(stringOff & 0xFFFFFFFFull);
    uint32_t hi = static_cast<uint32_t>(stringOff >> 32);
    std::memcpy(&file[8], &lo, 4);
    std::memcpy(&file[12], &hi, 4);

    // String table
    AppendU32(file, static_cast<uint32_t>(st.strings.size()));
    for (const auto& s : st.strings) {
        AppendCStr(file, s);
    }

    fs::create_directories(path.parent_path());
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    out.write(reinterpret_cast<const char*>(file.data()), static_cast<std::streamsize>(file.size()));
}

} // namespace

// ── Tests ─────────────────────────────────────────────────────────────────

static void TestXmlUtil() {
    CHECK(XmlUtil::Escape("a&b<c>d\"e'f") == "a&amp;b&lt;c&gt;d&quot;e&apos;f");
    CHECK(XmlUtil::Unescape("a&amp;b&lt;c&gt;d&quot;e&apos;f") == "a&b<c>d\"e'f");
    // Decimal & hex numeric entities, including multi-byte UTF-8 (U+00E9 = é, U+1F3AE = 🎮)
    CHECK(XmlUtil::Unescape("Caf&#233; &#x1F3AE;") == "Caf\xC3\xA9 \xF0\x9F\x8E\xAE");
    // Invalid / NUL numeric entity must be left intact or skipped safely (no NUL byte injected)
    std::string nulRes = XmlUtil::Unescape("a&#0;b&#x110000;c");
    CHECK(nulRes.find('\0') == std::string::npos);
    // Unterminated / unknown entities pass through cleanly
    CHECK(XmlUtil::Unescape("100% &unknown; &") == "100% &unknown; &");
}

static void TestV4PathsAndFormat() {
    using namespace CloudRedirectV4;

    // Segment safety
    CHECK(IsSafePathSegment("0100F2C0115B6000"));
    CHECK(IsSafePathSegment("main"));
    CHECK(IsSafePathSegment("steam_342344800"));
    CHECK(!IsSafePathSegment(""));
    CHECK(!IsSafePathSegment("."));
    CHECK(!IsSafePathSegment(".."));
    CHECK(!IsSafePathSegment("a/b"));
    CHECK(!IsSafePathSegment("a\\b"));
    CHECK(!IsSafePathSegment("C:"));
    CHECK(!IsSafePathSegment("tab\tseg"));
    CHECK(!IsSafePathSegment(std::string("nul\0byte", 8)));

    GameKey okKey{"switch", "main", "0100F2C0115B6000"};
    CHECK(okKey.valid());
    GameKey badKey{"../evil", "main", "123"};
    CHECK(!badKey.valid());
    GameKey badKey2{"steam", "p:1", "440"};
    CHECK(!badKey2.valid());

    // Highly compressible 2 MB all-zeroes save blob (compression ratio > 100x;
    // must decompress cleanly now that raw-size cap is bounded rather than 4x compressed).
    std::vector<uint8_t> twoMbZeroes(2u * 1024u * 1024u, 0x00);
    std::vector<uint8_t> compressed;
    CHECK(Format::TryCompressBlob(twoMbZeroes, compressed));
    CHECK(compressed.size() < 32u * 1024u);

    std::vector<uint8_t> decompressed;
    CHECK(Format::DecompressBlob(compressed, twoMbZeroes.size(), decompressed));
    CHECK(decompressed == twoMbZeroes);

    // Expected size mismatch must fail cleanly
    std::vector<uint8_t> wrongOut;
    CHECK(!Format::DecompressBlob(compressed, twoMbZeroes.size() - 1, wrongOut));

    // Corrupt compressed stream must fail cleanly
    std::vector<uint8_t> corrupt = {0xDE, 0xAD, 0xBE, 0xEF, 0x01, 0x02};
    CHECK(!Format::DecompressBlob(corrupt, 128, wrongOut));
}

static void TestJsonSafety() {
    auto v = Json::Parse("{\"a\":1,\"b\":\"hi\\n\\\"there\\\"\",\"c\":[true,false,null,3.5]}");
    CHECK(v.type == Json::Type::Object);
    CHECK(v["a"].integer() == 1);
    CHECK(v["b"].str() == "hi\n\"there\"");
    CHECK(v["c"].size() == 4);
    CHECK(v["c"][size_t(0)].boolean() == true);
    CHECK(v["c"][size_t(1)].boolean() == false);
    CHECK(v["c"][size_t(2)].isNull());

    auto rt = Json::Parse(Json::Stringify(v));
    CHECK(Json::DeepEqual(v, rt));

    // Safe integer() conversions on NaN, +Inf, -Inf, and huge out-of-range doubles (no UB)
    Json::Value nanVal = Json::Number(std::numeric_limits<double>::quiet_NaN());
    CHECK(nanVal.integer() == 0);
    CHECK(Json::Stringify(nanVal) == "null");

    Json::Value infVal = Json::Number(std::numeric_limits<double>::infinity());
    CHECK(infVal.integer() == 0);
    CHECK(Json::Stringify(infVal) == "null");

    Json::Value hugePos = Json::Number(1e30);
    CHECK(hugePos.integer() == (std::numeric_limits<int64_t>::max)());

    Json::Value hugeNeg = Json::Number(-1e30);
    CHECK(hugeNeg.integer() == (std::numeric_limits<int64_t>::min)());
}

static void TestStatsMerge() {
    using namespace StatsStore;
    const uint32_t nowUnix = 1796000000u; // fixed reference day
    const uint32_t today = nowUnix / kSecondsPerDay;

    // 1. Playtime merge: per-device max, legacy discount, __migrated_localconfig exclusion,
    //    14-day window pruning (old & future skew), and kMaxPlausiblePlaytimeMinutes clamp.
    PlaytimeData dst;
    dst.daysTracked = true;
    dst.lastPlayedTime = nowUnix - 1000;
    dst.perDevice["PC-A"].windows = 120;
    dst.perDevice["PC-A"].days[today] = 30;
    dst.perDevice["PC-A"].days[today - 20] = 500; // older than 14 days -> pruned
    dst.perDevice["PC-A"].days[today + 5]  = 999; // future skew -> pruned

    PlaytimeData src;
    src.daysTracked = true;
    src.lastPlayedTime = nowUnix;
    src.perDevice["PC-A"].windows = 150; // newer PC-A value
    src.perDevice["PC-A"].days[today] = 45;
    src.perDevice["DECK"].lin = 80;
    src.perDevice["DECK"].days[today - 3] = 25;
    src.perDevice["__migrated_localconfig"].windows = 9999; // reconcile-owned key must not merge from remote

    MergePlaytime(dst, src, nowUnix);

    // Merging a legacy-only blob must discount __legacy_* against already-accounted real devices.
    PlaytimeData legacyOnly;
    legacyOnly.perDevice["__legacy_windows"].windows = 100; // <= 150 on real Windows devices -> discounted to 0
    MergePlaytime(dst, legacyOnly, nowUnix);

    CHECK(dst.playtimeWindows == 150);
    CHECK(dst.playtimeLinux == 80);
    CHECK(dst.minutesForever == 230);
    CHECK(dst.minutesLastTwoWeeks == 70); // 45 + 25; expired & future days pruned
    CHECK(dst.lastPlayedTime == nowUnix);
    CHECK(dst.perDevice["PC-A"].days.count(today - 20) == 0);
    CHECK(dst.perDevice["PC-A"].days.count(today + 5) == 0);

    // Clamp implausible playtime
    PlaytimeData huge;
    huge.perDevice["BUGGY"].windows = kMaxPlausiblePlaytimeMinutes + 50000;
    RecomputePlaytimeTotals(huge, true, nowUnix);
    CHECK(huge.minutesForever == kMaxPlausiblePlaytimeMinutes);
    CHECK(huge.playtimeWindows == kMaxPlausiblePlaytimeMinutes);

    // 2. Achievement merge: monotonic OR; keeps existing non-zero unlock time and fills missing ones
    AchievementBlock a1{};
    a1.statId = 1;
    a1.bits = (1u << 0) | (1u << 2);
    a1.unlockTimes[0] = 1700000500u;
    a1.unlockTimes[2] = 1700000600u;

    AchievementBlock a2{};
    a2.statId = 1;
    a2.bits = (1u << 0) | (1u << 1);
    a2.unlockTimes[0] = 1700000100u;
    a2.unlockTimes[1] = 1700000200u;

    std::vector<AchievementBlock> dstAch = {a1};
    std::vector<AchievementBlock> srcAch = {a2};
    CHECK(MergeAchievements(dstAch, srcAch));
    CHECK(dstAch.size() == 1);
    CHECK(dstAch[0].bits == ((1u << 0) | (1u << 1) | (1u << 2)));
    CHECK(dstAch[0].unlockTimes[0] == 1700000500u);
    CHECK(dstAch[0].unlockTimes[1] == 1700000200u);
    CHECK(dstAch[0].unlockTimes[2] == 1700000600u);
    CHECK(CountUnlockedAchievements(dstAch) == 3);

    // ReconcileAchievementBits propagates AchievementBlock bits -> StatEntry value
    std::vector<StatEntry> stats = {{1u, (1u << 3), StatMerge::BitwiseOr}};
    CHECK(ReconcileAchievementBits(stats, dstAch));
    CHECK(stats[0].value == ((1u << 0) | (1u << 1) | (1u << 2) | (1u << 3)));

    // 3. Stat value merge strategies: BitwiseOr, MaxInt (signed), MaxFloat
    float fLow = -1.5f, fHigh = 42.25f;
    uint32_t uLow = 0, uHigh = 0;
    std::memcpy(&uLow, &fLow, 4);
    std::memcpy(&uHigh, &fHigh, 4);

    std::vector<StatEntry> dstStats = {
        {10u, 0x05u, StatMerge::BitwiseOr},
        {11u, static_cast<uint32_t>(-10), StatMerge::MaxInt},
        {12u, uLow, StatMerge::MaxFloat},
    };
    std::vector<StatEntry> srcStats = {
        {10u, 0x0Au, StatMerge::BitwiseOr},
        {11u, static_cast<uint32_t>(-2), StatMerge::MaxInt},
        {12u, uHigh, StatMerge::MaxFloat},
    };
    CHECK(MergeStatValues(dstStats, srcStats));
    CHECK(dstStats[0].value == 0x0Fu);
    CHECK(static_cast<int32_t>(dstStats[1].value) == -2);
    CHECK(dstStats[2].value == uHigh);

    // 4. JSON roundtrip + CRC determinism
    AppStats app{};
    app.stats = dstStats;
    app.achievements = dstAch;
    app.playtime = dst;
    app.crcStats = ComputeStatsCrc(app);
    CHECK(app.crcStats != 0);

    std::string serialized = BuildAppStatsJson(app);
    AppStats parsed{};
    CHECK(ParseAppStatsJson(serialized, parsed, nowUnix));
    CHECK(parsed.playtime.minutesForever == 230);
    CHECK(parsed.playtime.minutesLastTwoWeeks == 70);
    CHECK(CountUnlockedAchievements(parsed.achievements) == 3);
    CHECK(ComputeStatsCrc(parsed) == app.crcStats);
}

static void TestAutoCloudAppInfoIndex() {
    fs::path tmpSteam = fs::temp_directory_path() / "cr_core_utils_appinfo_test";
    std::error_code ec;
    fs::remove_all(tmpSteam, ec);

    fs::path appInfo = tmpSteam / "appcache" / "appinfo.vdf";
    WriteSyntheticAppInfoVdf(appInfo, 424242u, "Synthetic Test RPG");

    std::string steamStr = tmpSteam.string();
    // Cold parse -> builds AppInfoIndex
    CHECK(AutoCloudScan::GetAppName(steamStr, 424242u) == "Synthetic Test RPG");
    // Warm cache hit
    CHECK(AutoCloudScan::GetAppName(steamStr, 424242u) == "Synthetic Test RPG");
    // Missing app
    CHECK(AutoCloudScan::GetAppName(steamStr, 999999u).empty());

    // Root overrides & rules reuse the same index
    auto overrides = AutoCloudScan::GetRootOverrides(steamStr, 424242u);
    CHECK(overrides.size() == 1);
    CHECK(overrides[0].root == "WinAppDataLocal");
    CHECK(overrides[0].useInstead == "LinuxXdgDataHome");
    CHECK(overrides[0].addPath == "testgame");

    auto rules = AutoCloudScan::GetRules(steamStr, 424242u, 0);
    CHECK(rules.size() == 1);
    CHECK(rules[0].cloudRoot == "WinAppDataLocal");
#ifdef _WIN32
    CHECK(rules[0].root == "WinAppDataLocal");
#else
    CHECK(rules[0].root == "LinuxXdgDataHome");
#endif
    CHECK(rules[0].pattern == "*.sav");
    CHECK(rules[0].recursive == true);

    // Rewrite with different name + size -> cache must invalidate cleanly!
    WriteSyntheticAppInfoVdf(appInfo, 424242u, "Synthetic Test RPG - Definitive Edition");
    CHECK(AutoCloudScan::GetAppName(steamStr, 424242u) == "Synthetic Test RPG - Definitive Edition");

    fs::remove_all(tmpSteam, ec);
}

static void TestQuotaCollisionPolicy() {
    using namespace CloudIntercept;
    uint32_t outFiles = 0;
    uint64_t outBytes = 0;

    // 0 or 1 rule: exact PICS quota preserved
    ComputeEffectiveCollisionQuota(0, 20, 1024 * 1024, outFiles, outBytes);
    CHECK(outFiles == 20 && outBytes == 1024 * 1024);

    ComputeEffectiveCollisionQuota(1, 20, 1024 * 1024, outFiles, outBytes);
    CHECK(outFiles == 20 && outBytes == 1024 * 1024);

    // 2 rules with low PICS quota: raised to 2 * 256 files and 2 * 64 MB
    ComputeEffectiveCollisionQuota(2, 20, 1024 * 1024, outFiles, outBytes);
    CHECK(outFiles == 2u * kCollisionFilesPerRoot);
    CHECK(outBytes == 2ull * kCollisionBytesPerRoot);

    // 3 rules with higher PICS quota: higher PICS values preserved
    ComputeEffectiveCollisionQuota(3, 5000, 1024ull * 1024 * 1024, outFiles, outBytes);
    CHECK(outFiles == 5000);
    CHECK(outBytes == 1024ull * 1024 * 1024);
}

int main() {
    TestXmlUtil();
    TestV4PathsAndFormat();
    TestJsonSafety();
    TestStatsMerge();
    TestAutoCloudAppInfoIndex();
    TestQuotaCollisionPolicy();

    if (g_failures == 0) {
        std::printf("ALL core_utils_tests PASSED!\n");
        return 0;
    }
    std::printf("%d FAILURE(S) in core_utils_tests\n", g_failures);
    return 1;
}
