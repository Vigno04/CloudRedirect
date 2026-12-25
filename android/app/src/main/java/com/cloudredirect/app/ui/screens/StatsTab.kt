package com.cloudredirect.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudredirect.app.R
import com.cloudredirect.app.ui.model.ActivityRow
import com.cloudredirect.app.ui.model.AppStatsSummary

@Composable
fun StatsTab(
    deviceName: String,
    sessions: List<ActivityRow>,
    statsByApp: Map<String, AppStatsSummary>,
    gameCount: Int
) {
    val sessionTotalMinutes = sessions.sumOf { ((it.endTs - it.startTs) / 60L).coerceAtLeast(0L) }
    val sessionAndroidMinutes = sessions.filter { it.platform == "android" }
        .sumOf { ((it.endTs - it.startTs) / 60L).coerceAtLeast(0L) }

    val statsTotalMinutes = statsByApp.values.sumOf { it.minutesForever }
    val statsPcMinutes = statsByApp.values.sumOf { it.windowsMinutes + it.linuxMinutes + it.macMinutes }
    val statsAndroidMinutes = statsByApp.values.sumOf { it.androidMinutes }
    val totalAchievements = statsByApp.values.sumOf { it.achievements.size }

    val totalMinutes = maxOf(statsTotalMinutes, sessionTotalMinutes)
    val androidMinutes = maxOf(statsAndroidMinutes, sessionAndroidMinutes)
    val pcMinutes = maxOf(statsPcMinutes, (totalMinutes - androidMinutes).coerceAtLeast(0L))

    // Group minutes by day index (last 84 days = 12 weeks GitHub-style heatmap).
    // Take maxOf(statsDay, sessionsDay) per day to prevent double-counting sessions already folded into stats.json.
    val todayDay = (System.currentTimeMillis() / 1000L) / 86400L
    val minsByDay = remember(sessions, statsByApp) {
        val fromStats = mutableMapOf<Long, Long>()
        for (app in statsByApp.values) {
            for ((dayIdx, mins) in app.days) {
                fromStats[dayIdx] = (fromStats[dayIdx] ?: 0L) + mins
            }
        }
        val fromSessions = mutableMapOf<Long, Long>()
        for (s in sessions) {
            val day = s.startTs / 86400L
            fromSessions[day] = (fromSessions[day] ?: 0L) + ((s.endTs - s.startTs) / 60L).coerceAtLeast(1L)
        }
        val merged = mutableMapOf<Long, Long>()
        merged.putAll(fromStats)
        for ((day, sMins) in fromSessions) {
            merged[day] = maxOf(merged[day] ?: 0L, sMins)
        }
        merged
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                KpiCard(stringResource(R.string.android_total_hours), stringResource(R.string.android_hours_minutes, (totalMinutes / 60).toString(), (totalMinutes % 60).toString()), Modifier.weight(1f))
                KpiCard(stringResource(R.string.android_tab_games), gameCount.toString(), Modifier.weight(1f))
                KpiCard(stringResource(R.string.android_tab_achievements), totalAchievements.toString(), Modifier.weight(1f))
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.android_activity_last12_weeks), fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (week in 11 downTo 0) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (dow in 0 until 7) {
                                    val dayIdx = todayDay - (week * 7L + (6 - dow))
                                    val m = minsByDay[dayIdx] ?: 0L
                                    val cellColor = when {
                                        m <= 0L -> Color(0xFF21262D)
                                        m < 30L -> Color(0xFF0E4429)
                                        m < 90L -> Color(0xFF006D32)
                                        m < 180L -> Color(0xFF26A641)
                                        else -> Color(0xFF39D353)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(14.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(cellColor)
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        stringResource(R.string.android_stats_device_footer, (pcMinutes / 60).toString(), (pcMinutes % 60).toString(), (androidMinutes / 60).toString(), (androidMinutes % 60).toString(), deviceName),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun KpiCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
    }
}
