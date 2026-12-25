#include "stats_merge.h"
#include "json.h"

#include <algorithm>
#include <chrono>
#include <cstring>

namespace StatsStore {

namespace {

uint32_t ResolveNowUnix(uint32_t nowUnix) {
    if (nowUnix != 0) return nowUnix;
    return static_cast<uint32_t>(std::chrono::duration_cast<std::chrono::seconds>(
        std::chrono::system_clock::now().time_since_epoch()).count());
}

uint32_t Crc32(const uint8_t* data, size_t len) {
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        crc ^= data[i];
        for (int j = 0; j < 8; ++j) {
            crc = (crc >> 1) ^ (0xEDB88320u & (-(int32_t)(crc & 1u)));
        }
    }
    return ~crc;
}

void AppendU32(std::vector<uint8_t>& buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

bool IsLegacyDeviceKey(const std::string& key) {
    return key.rfind("__legacy_", 0) == 0;
}

bool IsReconcileOwnedKey(const std::string& key) {
    return key == "__migrated_localconfig";
}

bool IsSyntheticKey(const std::string& key) {
    return IsLegacyDeviceKey(key) || IsReconcileOwnedKey(key);
}

StatMerge EffectiveMerge(StatMerge a, StatMerge b) {
    if (a != StatMerge::Overwrite) return a;
    return b;
}

uint32_t MergedValue(uint32_t dst, uint32_t src, StatMerge method) {
    switch (method) {
        case StatMerge::BitwiseOr:
            return dst | src;
        case StatMerge::MaxInt: {
            int32_t d = 0, s = 0;
            std::memcpy(&d, &dst, 4);
            std::memcpy(&s, &src, 4);
            return (s > d) ? src : dst;
        }
        case StatMerge::MaxFloat: {
            float df = 0.0f, sf = 0.0f;
            std::memcpy(&df, &dst, 4);
            std::memcpy(&sf, &src, 4);
            return (sf > df) ? src : dst;
        }
        default:
            return src;
    }
}

} // namespace

uint32_t ComputeStatsCrc(const AppStats& stats) {
    std::vector<const StatEntry*> sortedStats;
    sortedStats.reserve(stats.stats.size());
    for (const auto& s : stats.stats) sortedStats.push_back(&s);
    std::sort(sortedStats.begin(), sortedStats.end(),
              [](const StatEntry* a, const StatEntry* b) { return a->statId < b->statId; });

    std::vector<uint8_t> buf;
    for (const auto* s : sortedStats) {
        AppendU32(buf, s->statId);
        AppendU32(buf, s->value);
    }

    std::vector<const AchievementBlock*> sortedAch;
    sortedAch.reserve(stats.achievements.size());
    for (const auto& a : stats.achievements) sortedAch.push_back(&a);
    std::sort(sortedAch.begin(), sortedAch.end(),
              [](const AchievementBlock* a, const AchievementBlock* b) { return a->statId < b->statId; });
    for (const auto* a : sortedAch) {
        AppendU32(buf, a->statId);
        AppendU32(buf, a->bits);
        for (int bit = 0; bit < 32; ++bit) {
            if (a->unlockTimes[bit]) {
                AppendU32(buf, static_cast<uint32_t>(bit));
                AppendU32(buf, a->unlockTimes[bit]);
            }
        }
    }

    return buf.empty() ? 0 : Crc32(buf.data(), buf.size());
}

uint32_t PruneAndSumRecentDays(PlaytimeData& pt, uint32_t nowUnix) {
    uint32_t now = ResolveNowUnix(nowUnix);
    uint64_t cutoff = (now > kTwoWeekDays * kSecondsPerDay)
        ? static_cast<uint64_t>(now) - kTwoWeekDays * kSecondsPerDay : 0;
    uint32_t maxDay = now / kSecondsPerDay + 1;
    uint64_t total = 0;
    for (auto& [dev, dp] : pt.perDevice) {
        for (auto it = dp.days.begin(); it != dp.days.end(); ) {
            uint64_t dayEnd = static_cast<uint64_t>(it->first) * kSecondsPerDay + kSecondsPerDay;
            if (dayEnd <= cutoff || it->first > maxDay) {
                it = dp.days.erase(it);
            } else {
                total += it->second;
                ++it;
            }
        }
    }
    return total > 0xFFFFFFFFull ? 0xFFFFFFFFu : static_cast<uint32_t>(total);
}

void RecomputePlaytimeTotals(PlaytimeData& pt, bool allowShrink, uint32_t nowUnix) {
    for (auto& [dev, dp] : pt.perDevice) {
        dp.windows = (std::min)(dp.windows, kMaxPlausiblePlaytimeMinutes);
        dp.mac     = (std::min)(dp.mac,     kMaxPlausiblePlaytimeMinutes);
        dp.lin     = (std::min)(dp.lin,     kMaxPlausiblePlaytimeMinutes);
        dp.android = (std::min)(dp.android, kMaxPlausiblePlaytimeMinutes);
    }
    uint32_t recentDays = PruneAndSumRecentDays(pt, nowUnix);
    uint64_t win = 0, mac = 0, lin = 0, andr = 0;
    for (const auto& [dev, dp] : pt.perDevice) {
        win += dp.windows; mac += dp.mac; lin += dp.lin; andr += dp.android;
    }
    auto clamp32 = [](uint64_t v) -> uint32_t {
        return v > 0xFFFFFFFFull ? 0xFFFFFFFFu : static_cast<uint32_t>(v);
    };
    if (allowShrink) {
        pt.playtimeWindows = clamp32(win);
        pt.playtimeMac     = clamp32(mac);
        pt.playtimeLinux   = clamp32(lin);
        pt.playtimeAndroid = clamp32(andr);
        pt.minutesForever  = clamp32(win + mac + lin + andr);
        if (pt.daysTracked)
            pt.minutesLastTwoWeeks = (std::min)(recentDays, pt.minutesForever);
        return;
    }
    pt.playtimeWindows = (std::max)(pt.playtimeWindows, clamp32(win));
    pt.playtimeMac     = (std::max)(pt.playtimeMac,     clamp32(mac));
    pt.playtimeLinux   = (std::max)(pt.playtimeLinux,   clamp32(lin));
    pt.playtimeAndroid = (std::max)(pt.playtimeAndroid, clamp32(andr));
    pt.minutesForever  = (std::max)(pt.minutesForever,  clamp32(win + mac + lin + andr));

    if (!pt.perDevice.empty()) {
        pt.playtimeWindows = (std::min)(pt.playtimeWindows, clamp32(win));
        pt.playtimeMac     = (std::min)(pt.playtimeMac,     clamp32(mac));
        pt.playtimeLinux   = (std::min)(pt.playtimeLinux,   clamp32(lin));
        pt.playtimeAndroid = (std::min)(pt.playtimeAndroid, clamp32(andr));
        pt.minutesForever  = (std::min)(pt.minutesForever,  clamp32(win + mac + lin + andr));
    }

    if (pt.daysTracked)
        pt.minutesLastTwoWeeks = (std::min)(recentDays, pt.minutesForever);
}

void MergePlaytime(PlaytimeData& dst, const PlaytimeData& src, uint32_t nowUnix) {
    bool srcHasRealKeys = false;
    for (const auto& [dev, sdp] : src.perDevice) {
        if (!IsSyntheticKey(dev)) { srcHasRealKeys = true; break; }
    }
    bool srcLegacyOnly = !src.perDevice.empty() && !srcHasRealKeys;

    for (const auto& [dev, sdp] : src.perDevice) {
        if (IsSyntheticKey(dev)) continue;
        DevicePlaytime& ddp = dst.perDevice[dev];
        ddp.windows = (std::max)(ddp.windows, sdp.windows);
        ddp.mac     = (std::max)(ddp.mac,     sdp.mac);
        ddp.lin     = (std::max)(ddp.lin,     sdp.lin);
        ddp.android = (std::max)(ddp.android, sdp.android);
        for (const auto& [day, mins] : sdp.days)
            ddp.days[day] = (std::max)(ddp.days[day], mins);
    }

    uint64_t realWin = 0, realMac = 0, realLin = 0;
    if (srcLegacyOnly) {
        for (const auto& [dev, ddp] : dst.perDevice) {
            if (IsLegacyDeviceKey(dev)) continue;
            realWin += ddp.windows; realMac += ddp.mac; realLin += ddp.lin;
        }
    }
    auto discounted = [](uint32_t legacyVal, uint64_t realSum) -> uint32_t {
        return legacyVal > realSum ? static_cast<uint32_t>(legacyVal - realSum) : 0u;
    };

    for (const auto& [dev, sdp] : src.perDevice) {
        if (IsReconcileOwnedKey(dev)) continue;
        if (!IsLegacyDeviceKey(dev)) continue;
        DevicePlaytime eff = sdp;
        if (srcLegacyOnly) {
            eff.windows = discounted(sdp.windows, realWin);
            eff.mac     = discounted(sdp.mac,     realMac);
            eff.lin     = discounted(sdp.lin,     realLin);
        }
        DevicePlaytime& ddp = dst.perDevice[dev];
        ddp.windows = (std::max)(ddp.windows, eff.windows);
        ddp.mac     = (std::max)(ddp.mac,     eff.mac);
        ddp.lin     = (std::max)(ddp.lin,     eff.lin);
    }

    dst.daysTracked = dst.daysTracked || src.daysTracked;
    if (!dst.daysTracked)
        dst.minutesLastTwoWeeks = (std::max)(dst.minutesLastTwoWeeks, src.minutesLastTwoWeeks);
    dst.lastPlayedTime = (std::max)(dst.lastPlayedTime, src.lastPlayedTime);
    RecomputePlaytimeTotals(dst, /*allowShrink=*/false, nowUnix);
}

bool MergeAchievements(std::vector<AchievementBlock>& dst,
                       const std::vector<AchievementBlock>& src) {
    bool changed = false;
    for (const auto& s : src) {
        AchievementBlock* d = nullptr;
        for (auto& a : dst) { if (a.statId == s.statId) { d = &a; break; } }
        if (!d) {
            dst.push_back(s);
            changed = true;
            continue;
        }
        if ((d->bits | s.bits) != d->bits) { d->bits |= s.bits; changed = true; }
        for (int bit = 0; bit < 32; ++bit) {
            if (d->unlockTimes[bit] == 0 && s.unlockTimes[bit] != 0) {
                d->unlockTimes[bit] = s.unlockTimes[bit];
                changed = true;
            }
            if (d->names[bit].empty() && !s.names[bit].empty())
                d->names[bit] = s.names[bit];
        }
    }
    return changed;
}

size_t CountUnlockedAchievements(const std::vector<AchievementBlock>& a) {
    size_t n = 0;
    for (const auto& blk : a)
        for (int bit = 0; bit < 32; ++bit)
            if (blk.unlockTimes[bit] != 0) ++n;
    return n;
}

bool ReconcileAchievementBits(std::vector<StatEntry>& stats,
                              std::vector<AchievementBlock>& achievements) {
    bool changed = false;
    for (auto& a : achievements) {
        for (auto& s : stats) {
            if (s.statId == a.statId) {
                if ((s.value | a.bits) != s.value) { s.value |= a.bits; changed = true; }
                break;
            }
        }
    }
    return changed;
}

bool MergeStatValues(std::vector<StatEntry>& dst,
                     const std::vector<StatEntry>& src) {
    bool changed = false;
    for (const auto& s : src) {
        bool found = false;
        for (auto& d : dst) {
            if (d.statId == s.statId) {
                StatMerge method = EffectiveMerge(d.merge, s.merge);
                if (d.merge == StatMerge::Overwrite && s.merge != StatMerge::Overwrite)
                    d.merge = s.merge;
                uint32_t merged = MergedValue(d.value, s.value, method);
                if (d.value != merged) { d.value = merged; changed = true; }
                found = true;
                break;
            }
        }
        if (!found) { dst.push_back(s); changed = true; }
    }
    return changed;
}

bool ParseAppStatsJson(const std::string& content, AppStats& out, uint32_t nowUnix) {
    auto root = Json::Parse(content);
    if (root.isNull()) return false;

    out.crcStats = static_cast<uint32_t>(root["crc_stats"].integer());
    out.stats.clear();
    out.achievements.clear();
    out.playtime = {};

    const auto& statsArr = root["stats"];
    if (statsArr.type == Json::Type::Array) {
        for (size_t i = 0; i < statsArr.size(); ++i) {
            const auto& item = statsArr[i];
            StatEntry e{};
            e.statId = static_cast<uint32_t>(item["id"].integer());
            e.value = static_cast<uint32_t>(item["value"].integer());
            const auto& mf = item["merge"];
            if (mf.type == Json::Type::Number)
                e.merge = static_cast<StatMerge>(static_cast<uint8_t>(mf.integer()));
            out.stats.push_back(e);
        }
    }

    const auto& achArr = root["achievements"];
    if (achArr.type == Json::Type::Array) {
        for (size_t i = 0; i < achArr.size(); ++i) {
            const auto& item = achArr[i];
            AchievementBlock blk{};
            blk.statId = static_cast<uint32_t>(item["stat_id"].integer());
            blk.bits = static_cast<uint32_t>(item["bits"].integer());
            const auto& times = item["unlock_times"];
            if (times.type == Json::Type::Array) {
                for (size_t j = 0; j < times.size() && j < 32; ++j)
                    blk.unlockTimes[j] = static_cast<uint32_t>(times[j].integer());
            }
            const auto& names = item["names"];
            if (names.type == Json::Type::Array) {
                for (size_t j = 0; j < names.size() && j < 32; ++j)
                    blk.names[j] = names[j].str();
            }
            out.achievements.push_back(blk);
        }
    }

    ReconcileAchievementBits(out.stats, out.achievements);

    const auto& pt = root["playtime"];
    if (pt.type == Json::Type::Object) {
        out.playtime.minutesForever      = static_cast<uint32_t>(pt["minutes_forever"].integer());
        out.playtime.minutesLastTwoWeeks = static_cast<uint32_t>(pt["minutes_2weeks"].integer());
        out.playtime.lastPlayedTime      = static_cast<uint32_t>(pt["last_played"].integer());
        out.playtime.playtimeWindows     = static_cast<uint32_t>(pt["windows"].integer());
        out.playtime.playtimeMac         = static_cast<uint32_t>(pt["mac"].integer());
        out.playtime.playtimeLinux       = static_cast<uint32_t>(pt["linux"].integer());
        out.playtime.playtimeAndroid     = static_cast<uint32_t>(pt["android"].integer());

        const auto& pd = pt["per_device"];
        if (pd.type == Json::Type::Object) {
            for (const auto& [dev, v] : pd.objVal) {
                if (v.type != Json::Type::Object) continue;
                DevicePlaytime dp;
                dp.windows = static_cast<uint32_t>(v["windows"].integer());
                dp.mac     = static_cast<uint32_t>(v["mac"].integer());
                dp.lin     = static_cast<uint32_t>(v["linux"].integer());
                dp.android = static_cast<uint32_t>(v["android"].integer());
                const auto& days = v["days"];
                if (days.type == Json::Type::Object) {
                    out.playtime.daysTracked = true;
                    for (const auto& [dayStr, mins] : days.objVal) {
                        try {
                            dp.days[static_cast<uint32_t>(std::stoul(dayStr))] =
                                static_cast<uint32_t>(mins.integer());
                        } catch (...) {}
                    }
                }
                out.playtime.perDevice[dev] = dp;
            }
        }
        if (out.playtime.perDevice.empty()) {
            if (out.playtime.playtimeWindows)
                out.playtime.perDevice["__legacy_windows"].windows = out.playtime.playtimeWindows;
            if (out.playtime.playtimeMac)
                out.playtime.perDevice["__legacy_mac"].mac = out.playtime.playtimeMac;
            if (out.playtime.playtimeLinux)
                out.playtime.perDevice["__legacy_linux"].lin = out.playtime.playtimeLinux;
            if (out.playtime.playtimeAndroid)
                out.playtime.perDevice["__legacy_android"].android = out.playtime.playtimeAndroid;
        }
        RecomputePlaytimeTotals(out.playtime, /*allowShrink=*/false, nowUnix);
    }

    return true;
}

std::string BuildAppStatsJson(const AppStats& stats) {
    Json::Value root = Json::Object();
    root.objVal["crc_stats"] = Json::Number(stats.crcStats);

    Json::Value statsArr = Json::Array();
    for (const auto& s : stats.stats) {
        Json::Value item = Json::Object();
        item.objVal["id"] = Json::Number(s.statId);
        item.objVal["value"] = Json::Number(s.value);
        if (s.merge != StatMerge::Overwrite)
            item.objVal["merge"] = Json::Number(static_cast<uint32_t>(s.merge));
        statsArr.arrVal.push_back(std::move(item));
    }
    root.objVal["stats"] = std::move(statsArr);

    Json::Value achArr = Json::Array();
    for (const auto& a : stats.achievements) {
        Json::Value item = Json::Object();
        item.objVal["stat_id"] = Json::Number(a.statId);
        item.objVal["bits"] = Json::Number(a.bits);
        Json::Value times = Json::Array();
        for (int i = 0; i < 32; ++i)
            times.arrVal.push_back(Json::Number(a.unlockTimes[i]));
        item.objVal["unlock_times"] = std::move(times);
        bool anyName = false;
        for (int i = 0; i < 32; ++i) {
            if (!a.names[i].empty()) { anyName = true; break; }
        }
        if (anyName) {
            Json::Value namesArr = Json::Array();
            for (int i = 0; i < 32; ++i)
                namesArr.arrVal.push_back(Json::String(a.names[i]));
            item.objVal["names"] = std::move(namesArr);
        }
        achArr.arrVal.push_back(std::move(item));
    }
    root.objVal["achievements"] = std::move(achArr);

    Json::Value pt = Json::Object();
    pt.objVal["minutes_forever"] = Json::Number(stats.playtime.minutesForever);
    pt.objVal["minutes_2weeks"]  = Json::Number(stats.playtime.minutesLastTwoWeeks);
    pt.objVal["last_played"]     = Json::Number(stats.playtime.lastPlayedTime);
    pt.objVal["windows"]         = Json::Number(stats.playtime.playtimeWindows);
    pt.objVal["mac"]             = Json::Number(stats.playtime.playtimeMac);
    pt.objVal["linux"]           = Json::Number(stats.playtime.playtimeLinux);
    if (stats.playtime.playtimeAndroid > 0)
        pt.objVal["android"] = Json::Number(stats.playtime.playtimeAndroid);

    Json::Value perDev = Json::Object();
    for (const auto& [dev, dp] : stats.playtime.perDevice) {
        Json::Value d = Json::Object();
        d.objVal["windows"] = Json::Number(dp.windows);
        d.objVal["mac"]     = Json::Number(dp.mac);
        d.objVal["linux"]   = Json::Number(dp.lin);
        if (dp.android > 0)
            d.objVal["android"] = Json::Number(dp.android);
        if (!dp.days.empty()) {
            Json::Value days = Json::Object();
            for (const auto& [day, mins] : dp.days)
                days.objVal[std::to_string(day)] = Json::Number(mins);
            d.objVal["days"] = std::move(days);
        }
        perDev.objVal[dev] = std::move(d);
    }
    pt.objVal["per_device"] = std::move(perDev);
    root.objVal["playtime"] = std::move(pt);

    return Json::Stringify(root);
}

std::string MergeAppStatsJson(const std::string& base, const std::string& incoming) {
    AppStats baseStats, incomingStats;
    bool haveBase = !base.empty() && ParseAppStatsJson(base, baseStats);
    bool haveIncoming = !incoming.empty() && ParseAppStatsJson(incoming, incomingStats);

    if (!haveBase && !haveIncoming) return incoming;
    if (!haveBase) return incoming;
    if (!haveIncoming) return base;

    MergePlaytime(baseStats.playtime, incomingStats.playtime);
    MergeAchievements(baseStats.achievements, incomingStats.achievements);
    MergeStatValues(baseStats.stats, incomingStats.stats);
    ReconcileAchievementBits(baseStats.stats, baseStats.achievements);
    baseStats.crcStats = ComputeStatsCrc(baseStats);
    return BuildAppStatsJson(baseStats);
}

} // namespace StatsStore
