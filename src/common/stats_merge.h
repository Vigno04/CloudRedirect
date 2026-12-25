#pragma once
#include "stats_store.h"
#include <cstdint>
#include <string>
#include <vector>

namespace StatsStore {

// Pure, unit-testable serialization, CRC, playtime recomputation, and merge helpers.
constexpr uint32_t kMaxPlausiblePlaytimeMinutes = 13u * 1000u * 1000u; // ~24.7 yrs
constexpr uint32_t kSecondsPerDay = 24u * 60u * 60u;
constexpr uint32_t kTwoWeekDays = 14u;

uint32_t ComputeStatsCrc(const AppStats& stats);

bool ParseAppStatsJson(const std::string& content, AppStats& out, uint32_t nowUnix = 0);
std::string BuildAppStatsJson(const AppStats& stats);

uint32_t PruneAndSumRecentDays(PlaytimeData& pt, uint32_t nowUnix = 0);
void RecomputePlaytimeTotals(PlaytimeData& pt, bool allowShrink = false, uint32_t nowUnix = 0);
void MergePlaytime(PlaytimeData& dst, const PlaytimeData& src, uint32_t nowUnix = 0);

bool MergeAchievements(std::vector<AchievementBlock>& dst,
                       const std::vector<AchievementBlock>& src);
size_t CountUnlockedAchievements(const std::vector<AchievementBlock>& a);
bool ReconcileAchievementBits(std::vector<StatEntry>& stats,
                              std::vector<AchievementBlock>& achievements);
bool MergeStatValues(std::vector<StatEntry>& dst,
                     const std::vector<StatEntry>& src);

} // namespace StatsStore
