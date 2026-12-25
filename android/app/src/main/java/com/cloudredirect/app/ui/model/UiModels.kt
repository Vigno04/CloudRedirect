package com.cloudredirect.app.ui.model

import androidx.annotation.StringRes
import com.cloudredirect.app.R
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

enum class MainTab(@StringRes val labelRes: Int) {
    Games(R.string.android_tab_games),
    Stats(R.string.android_tab_stats),
    Settings(R.string.android_tab_settings)
}

data class GameSummary(
    val system: String,
    val profile: String,
    val gameId: String,
    val title: String,
    val cn: Long,
    val updatedAt: Long,
    val deviceName: String,
    val platform: String,
    val fileCount: Int,
    val isV3: Boolean = false
)

data class PendingLimboProfile(
    val system: String,
    val localProfileId: String,
    val gameIds: List<String>
)

data class CloudProfileRow(
    val system: String,
    val profileId: String,
    val displayName: String,
    val mappedDevices: Map<String, String>
)

data class SnapshotRow(
    val cn: Long,
    val parentCn: Long,
    val ts: Long,
    val deviceName: String,
    val platform: String,
    val source: String,
    val pinned: Boolean,
    val note: String,
    val fileCount: Int,
    val totalBytes: Long
)

data class ActivityRow(
    val gameId: String,
    val startTs: Long,
    val endTs: Long,
    val platform: String,
    val source: String
)

data class UnlockedAchievementRow(
    val name: String,
    val unlockTime: Long,
    val statId: Int,
    val bit: Int
)

data class AppStatsSummary(
    val minutesForever: Long,
    val minutesTwoWeeks: Long,
    val lastPlayed: Long,
    val windowsMinutes: Long,
    val linuxMinutes: Long,
    val macMinutes: Long,
    val androidMinutes: Long,
    val perDevice: Map<String, Long>,
    val days: Map<Long, Long>,
    val achievements: List<UnlockedAchievementRow>
)

fun parseProfileStatsMap(root: JSONObject?): Map<String, AppStatsSummary> {
    if (root == null) return emptyMap()
    val result = mutableMapOf<String, AppStatsSummary>()
    val keys = root.keys()
    while (keys.hasNext()) {
        val appId = keys.next()
        val appObj = root.optJSONObject(appId) ?: continue
        val pt = appObj.optJSONObject("playtime")
        val forever = pt?.optLong("minutes_forever", 0L) ?: 0L
        val twoWeeks = pt?.optLong("minutes_2weeks", 0L) ?: 0L
        val lastPlayed = pt?.optLong("last_played", 0L) ?: 0L
        val winM = pt?.optLong("windows", 0L) ?: 0L
        val linM = pt?.optLong("linux", 0L) ?: 0L
        val macM = pt?.optLong("mac", 0L) ?: 0L
        val andM = pt?.optLong("android", 0L) ?: 0L

        val perDev = mutableMapOf<String, Long>()
        val dayBuckets = mutableMapOf<Long, Long>()
        val pdObj = pt?.optJSONObject("per_device")
        if (pdObj != null) {
            val dk = pdObj.keys()
            while (dk.hasNext()) {
                val devName = dk.next()
                val dv = pdObj.optJSONObject(devName) ?: continue
                val devTotal = dv.optLong("windows", 0L) + dv.optLong("linux", 0L) +
                    dv.optLong("mac", 0L) + dv.optLong("android", 0L)
                if (devTotal > 0L && !devName.startsWith("__legacy_")) {
                    perDev[devName] = devTotal
                }
                val daysObj = dv.optJSONObject("days")
                if (daysObj != null) {
                    val dayKeys = daysObj.keys()
                    while (dayKeys.hasNext()) {
                        val dayStr = dayKeys.next()
                        val dayIdx = dayStr.toLongOrNull() ?: continue
                        val mins = daysObj.optLong(dayStr, 0L)
                        if (mins > 0L) dayBuckets[dayIdx] = (dayBuckets[dayIdx] ?: 0L) + mins
                    }
                }
            }
        }

        val unlocked = mutableListOf<UnlockedAchievementRow>()
        val achArr = appObj.optJSONArray("achievements")
        if (achArr != null) {
            for (i in 0 until achArr.length()) {
                val blk = achArr.optJSONObject(i) ?: continue
                val statId = blk.optInt("stat_id", 0)
                val bits = blk.optLong("bits", 0L)
                val times = blk.optJSONArray("unlock_times")
                val names = blk.optJSONArray("names")
                for (b in 0 until 32) {
                    if ((bits and (1L shl b)) != 0L) {
                        val ts = times?.optLong(b, 0L) ?: 0L
                        val rawName = names?.optString(b).orEmpty()
                        val label = rawName.ifBlank { "Achievement #$statId:$b" }
                        unlocked.add(UnlockedAchievementRow(label, ts, statId, b))
                    }
                }
            }
        }

        val seenNames = unlocked.map { it.name }.toMutableSet()
        val gseObj = appObj.optJSONObject("gse_achievements")
        if (gseObj != null) {
            val gk = gseObj.keys()
            while (gk.hasNext()) {
                val achName = gk.next()
                val av = gseObj.optJSONObject(achName) ?: continue
                if (av.optBoolean("earned", false) && seenNames.add(achName)) {
                    unlocked.add(UnlockedAchievementRow(achName, av.optLong("earned_time", 0L), 0, 0))
                }
            }
        }

        result[appId] = AppStatsSummary(
            minutesForever = forever,
            minutesTwoWeeks = twoWeeks,
            lastPlayed = lastPlayed,
            windowsMinutes = winM,
            linuxMinutes = linM,
            macMinutes = macM,
            androidMinutes = andM,
            perDevice = perDev,
            days = dayBuckets,
            achievements = unlocked.sortedByDescending { it.unlockTime }
        )
    }
    return result
}

fun formatTs(ts: Long, neverLabel: String = "Never"): String {
    if (ts <= 0L) return neverLabel
    return SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault()).format(Date(ts * 1000L))
}

fun sanitizePathSegment(raw: String): String =
    raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "default" }.take(128)

/**
 * SemVer 2.0 comparator supporting numeric prerelease identifiers (e.g. `4.1.6-beta.10 > 4.1.6-beta.2`,
 * `4.1.6-beta10 > 4.1.6-beta2`, and stable `4.1.6 > 4.1.6-rc.1`).
 */
fun compareSemVer(latest: String, current: String): Int {
    fun parse(v: String): Pair<List<Int>, String> {
        val clean = v.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val dashIdx = clean.indexOf('-')
        val core = if (dashIdx >= 0) clean.substring(0, dashIdx) else clean
        val pre = if (dashIdx >= 0) clean.substring(dashIdx + 1) else ""
        val nums = core.split('.').map { it.toIntOrNull() ?: 0 }
        return nums to pre
    }

    fun comparePreSegment(a: String, b: String): Int {
        val aNum = a.toLongOrNull()
        val bNum = b.toLongOrNull()
        if (aNum != null && bNum != null) return aNum.compareTo(bNum)
        if (aNum != null) return -1
        if (bNum != null) return 1

        // Handle alphanumeric segments like "beta2" vs "beta10" naturally
        val re = Regex("^([A-Za-z_-]+)(\\d+)$")
        val am = re.matchEntire(a)
        val bm = re.matchEntire(b)
        if (am != null && bm != null && am.groupValues[1].equals(bm.groupValues[1], ignoreCase = true)) {
            val an = am.groupValues[2].toLongOrNull() ?: 0L
            val bn = bm.groupValues[2].toLongOrNull() ?: 0L
            return an.compareTo(bn)
        }
        return a.compareTo(b, ignoreCase = true)
    }

    val (lNums, lPre) = parse(latest)
    val (cNums, cPre) = parse(current)
    val maxLen = maxOf(lNums.size, cNums.size)
    for (i in 0 until maxLen) {
        val l = lNums.getOrElse(i) { 0 }
        val c = cNums.getOrElse(i) { 0 }
        if (l != c) return l.compareTo(c)
    }
    return when {
        lPre.isEmpty() && cPre.isEmpty() -> 0
        lPre.isEmpty() -> 1
        cPre.isEmpty() -> -1
        else -> {
            val lParts = lPre.split('.')
            val cParts = cPre.split('.')
            val n = minOf(lParts.size, cParts.size)
            for (i in 0 until n) {
                val cmp = comparePreSegment(lParts[i], cParts[i])
                if (cmp != 0) return cmp
            }
            lParts.size.compareTo(cParts.size)
        }
    }
}

private const val MAX_IMPORT_ZIP_ENTRIES = 10_000
private const val MAX_IMPORT_ZIP_BYTES = 512L * 1024L * 1024L

/**
 * Extracts a ZIP stream into a temporary directory with Zip-Slip and Zip-Bomb checks.
 * Returns the number of extracted files; throws [IOException] if invalid or limits are exceeded.
 */
fun extractZipSafely(input: InputStream, destDir: File): Int {
    destDir.mkdirs()
    val canonicalDest = destDir.canonicalPath + File.separator
    val buf = ByteArray(8192)
    var entryCount = 0
    var fileCount = 0
    var totalBytes = 0L

    ZipInputStream(input).use { zis ->
        var entry = zis.nextEntry
        while (entry != null) {
            entryCount++
            if (entryCount > MAX_IMPORT_ZIP_ENTRIES) {
                throw IOException("ZIP archive exceeds maximum entry limit ($MAX_IMPORT_ZIP_ENTRIES)")
            }
            if (!entry.isDirectory) {
                val outFile = File(destDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalDest)) {
                    throw IOException("Illegal ZIP entry path: ${entry.name}")
                }
                outFile.parentFile?.mkdirs()
                FileOutputStream(outFile).use { fos ->
                    var r: Int
                    while (zis.read(buf).also { r = it } != -1) {
                        totalBytes += r
                        if (totalBytes > MAX_IMPORT_ZIP_BYTES) {
                            throw IOException("ZIP archive exceeds 512 MB uncompressed limit")
                        }
                        fos.write(buf, 0, r)
                    }
                }
                fileCount++
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
    }
    return fileCount
}
