package com.cloudredirect.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.cloudredirect.app.BuildConfig
import com.cloudredirect.app.R
import com.cloudredirect.app.core.MigrationRunner
import com.cloudredirect.app.core.OAuthProviderService
import com.cloudredirect.app.core.SteamMetadataStore
import com.cloudredirect.app.core.SystemIconStore
import com.cloudredirect.app.core.V4CloudClient
import com.cloudredirect.app.security.AppApprovalStore
import com.cloudredirect.app.security.ApprovedApp
import com.cloudredirect.app.security.BlockedApp
import com.cloudredirect.app.security.PendingAppRequest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private val DarkPalette = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF06202E),
    primaryContainer = Color(0xFF0C4A6E),
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = Color(0xFF818CF8),
    tertiary = Color(0xFF34D399),
    background = Color(0xFF0D1117),
    surface = Color(0xFF161B22),
    surfaceVariant = Color(0xFF21262D),
    onBackground = Color(0xFFE6EDF3),
    onSurface = Color(0xFFE6EDF3),
    onSurfaceVariant = Color(0xFF8B949E),
    outline = Color(0xFF30363D)
)

class MainActivity : ComponentActivity() {
    private val openSettingsNonce = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getStringExtra("open_tab") == "settings") {
            openSettingsNonce.value += 1
        }
        setContent {
            MaterialTheme(colorScheme = DarkPalette) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CloudRedirectApp(openSettingsSignal = openSettingsNonce.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getStringExtra("open_tab") == "settings") {
            openSettingsNonce.value += 1
        }
    }
}

private enum class MainTab(@androidx.annotation.StringRes val labelRes: Int) {
    Games(R.string.android_tab_games),
    Stats(R.string.android_tab_stats),
    Settings(R.string.android_tab_settings)
}

private data class GameSummary(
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

private data class PendingLimboProfile(
    val system: String,
    val localProfileId: String,
    val gameIds: List<String>
)

private data class CloudProfileRow(
    val system: String,
    val profileId: String,
    val displayName: String,
    val mappedDevices: Map<String, String>
)

private data class SnapshotRow(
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

private data class ActivityRow(
    val gameId: String,
    val startTs: Long,
    val endTs: Long,
    val platform: String,
    val source: String
)

private data class UnlockedAchievementRow(
    val name: String,
    val unlockTime: Long,
    val statId: Int,
    val bit: Int
)

private data class AppStatsSummary(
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

private fun parseProfileStatsMap(root: org.json.JSONObject?): Map<String, AppStatsSummary> {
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

private fun formatTs(ts: Long, neverLabel: String = "Never"): String {
    if (ts <= 0L) return neverLabel
    return SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault()).format(Date(ts * 1000L))
}

private fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
    val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
    return pm.isIgnoringBatteryOptimizations(ctx.packageName)
}

private fun hasNotificationPermission(ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
}

@SuppressLint("BatteryLife")
private fun requestIgnoreBatteryOptimizations(ctx: Context) {
    runCatching {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${ctx.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }.onFailure {
        runCatching {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(fallback)
        }
    }
}

private fun openAppSettings(ctx: Context) {
    runCatching {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${ctx.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }
}

private fun compareSemVer(latest: String, current: String): Int {
    fun parse(v: String): Pair<List<Int>, String> {
        val clean = v.trim().removePrefix("v").removePrefix("V")
        val dashIdx = clean.indexOf('-')
        val core = if (dashIdx >= 0) clean.substring(0, dashIdx) else clean
        val pre = if (dashIdx >= 0) clean.substring(dashIdx + 1) else ""
        val nums = core.split('.').map { it.toIntOrNull() ?: 0 }
        return nums to pre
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
        lPre.isEmpty() && cPre.isNotEmpty() -> 1
        lPre.isNotEmpty() && cPre.isEmpty() -> -1
        else -> lPre.compareTo(cPre)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudRedirectApp(openSettingsSignal: Int = 0) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { V4CloudClient(ctx) }
    val oauth = remember { OAuthProviderService(ctx) }

    var activeTab by remember { mutableStateOf(MainTab.Games) }
    var selectedGame by remember { mutableStateOf<GameSummary?>(null) }

    var activeProvider by remember { mutableStateOf(client.activeProvider) }
    var isAuthenticated by remember { mutableStateOf(false) }
    var formatKind by remember { mutableStateOf("checking") }
    var v3Accounts by remember { mutableStateOf<List<String>>(emptyList()) }
    var showV3Dialog by remember { mutableStateOf(false) }
    var showProviderDialog by remember { mutableStateOf(false) }
    var providerDialogInitialMode by remember { mutableStateOf("menu") }
    var providerDialogLocked by remember { mutableStateOf(false) }
    var showConnectionStatusDialog by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("") }
    var isErrorBanner by remember { mutableStateOf(false) }
    var isBusy by remember { mutableStateOf(false) }

    // Permissions state (mandatory onboarding popups if missing)
    var notifGranted by remember { mutableStateOf(hasNotificationPermission(ctx)) }
    var batteryOk by remember { mutableStateOf(isIgnoringBatteryOptimizations(ctx)) }
    var permissionStepDismissed by remember { mutableStateOf(false) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notifGranted = granted
    }

    // Data state (stale-while-revalidate: hydrate games immediately from local disk cache)
    fun parseCachedGames(prov: String): List<GameSummary> {
        val arr = client.loadCachedGamesJson(prov) ?: return emptyList()
        val out = mutableListOf<GameSummary>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                GameSummary(
                    system = o.optString("system"),
                    profile = o.optString("profile"),
                    gameId = o.optString("game_id"),
                    title = o.optString("title"),
                    cn = o.optLong("cn", 0L),
                    updatedAt = o.optLong("updated_at", 0L),
                    deviceName = o.optString("device_name"),
                    platform = o.optString("platform"),
                    fileCount = o.optInt("file_count", 0),
                    isV3 = o.optBoolean("is_v3", false)
                )
            )
        }
        return out
    }

    fun persistGamesCache(prov: String, list: List<GameSummary>) {
        val arr = org.json.JSONArray()
        for (g in list) {
            arr.put(
                org.json.JSONObject().apply {
                    put("system", g.system)
                    put("profile", g.profile)
                    put("game_id", g.gameId)
                    put("title", g.title)
                    put("cn", g.cn)
                    put("updated_at", g.updatedAt)
                    put("device_name", g.deviceName)
                    put("platform", g.platform)
                    put("file_count", g.fileCount)
                    put("is_v3", g.isV3)
                }
            )
        }
        client.saveCachedGamesJson(prov, arr)
    }

    var games by remember(activeProvider) { mutableStateOf(parseCachedGames(activeProvider)) }
    var statsByApp by remember(activeProvider) { mutableStateOf(parseProfileStatsMap(client.loadCachedStatsJson(activeProvider))) }
    var pendingApps by remember { mutableStateOf(AppApprovalStore.listPending(ctx)) }
    var approvedApps by remember { mutableStateOf(AppApprovalStore.listApproved(ctx)) }
    var blockedApps by remember { mutableStateOf(AppApprovalStore.listBlocked(ctx)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                pendingApps = AppApprovalStore.listPending(ctx)
                approvedApps = AppApprovalStore.listApproved(ctx)
                blockedApps = AppApprovalStore.listBlocked(ctx)
                notifGranted = hasNotificationPermission(ctx)
                batteryOk = isIgnoringBatteryOptimizations(ctx)
                if (notifGranted && batteryOk) {
                    permissionStepDismissed = true
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var limboProfiles by remember { mutableStateOf<List<PendingLimboProfile>>(emptyList()) }
    var cloudProfiles by remember { mutableStateOf<List<CloudProfileRow>>(emptyList()) }
    var activityRows by remember(activeProvider) { mutableStateOf<List<ActivityRow>>(emptyList()) }
    val migrationState by MigrationRunner.state.collectAsState()

    LaunchedEffect(openSettingsSignal) {
        if (openSettingsSignal > 0) {
            selectedGame = null
            activeTab = MainTab.Settings
            pendingApps = AppApprovalStore.listPending(ctx)
            approvedApps = AppApprovalStore.listApproved(ctx)
            blockedApps = AppApprovalStore.listBlocked(ctx)
            val limboJson = client.listPendingProfiles()
            val lArr = limboJson.optJSONArray("pending")
            val parsedLimbo = mutableListOf<PendingLimboProfile>()
            if (lArr != null) {
                for (i in 0 until lArr.length()) {
                    val o = lArr.optJSONObject(i) ?: continue
                    val gArr = o.optJSONArray("game_ids")
                    val gIds = mutableListOf<String>()
                    if (gArr != null) for (j in 0 until gArr.length()) gIds.add(gArr.optString(j))
                    parsedLimbo.add(PendingLimboProfile(o.optString("system"), o.optString("local_profile_id"), gIds))
                }
            }
            limboProfiles = parsedLimbo
        }
    }

    fun setStatus(msg: String, error: Boolean = false) {
        statusMessage = msg
        isErrorBanner = error
    }

    fun refreshAll() {
        notifGranted = hasNotificationPermission(ctx)
        batteryOk = isIgnoringBatteryOptimizations(ctx)
        pendingApps = AppApprovalStore.listPending(ctx)
        approvedApps = AppApprovalStore.listApproved(ctx)
        blockedApps = AppApprovalStore.listBlocked(ctx)

        scope.launch {
            isBusy = true
            // 1. Local limbo profiles
            val limboJson = client.listPendingProfiles()
            val lArr = limboJson.optJSONArray("pending")
            val parsedLimbo = mutableListOf<PendingLimboProfile>()
            if (lArr != null) {
                for (i in 0 until lArr.length()) {
                    val o = lArr.optJSONObject(i) ?: continue
                    val gArr = o.optJSONArray("game_ids")
                    val gIds = mutableListOf<String>()
                    if (gArr != null) for (j in 0 until gArr.length()) gIds.add(gArr.optString(j))
                    parsedLimbo.add(PendingLimboProfile(o.optString("system"), o.optString("local_profile_id"), gIds))
                }
            }
            limboProfiles = parsedLimbo

            // 2. Auth check (also verify tokens_gdrive.json matches any configured personal OAuth key)
            val authRes = client.authStatus(activeProvider)
            val authed = authRes.optBoolean("authenticated", false) &&
                (activeProvider != "gdrive" || oauth.isGDriveTokenMatchingCustomKey())
            isAuthenticated = authed
            if (!authed) {
                formatKind = "not_logged_in"
                games = emptyList()
                isBusy = false
                return@launch
            }

            // 3. Format detection (v3 vs v4 vs empty)
            val fmt = client.detectFormat(activeProvider)
            val kind = fmt.optString("kind", "error")
            formatKind = kind
            if (kind == "v3" || kind == "migration_in_progress") {
                val aArr = fmt.optJSONArray("v3_accounts")
                val list = mutableListOf<String>()
                if (aArr != null) for (i in 0 until aArr.length()) list.add(aArr.optString(i))
                v3Accounts = list

                // Show existing v3 games so the Games tab isn't empty!
                val disc = client.discoverV3Games(activeProvider)
                val gArr = disc.optJSONArray("games")
                val v3List = mutableListOf<GameSummary>()
                if (gArr != null) {
                    for (i in 0 until gArr.length()) {
                        val o = gArr.optJSONObject(i) ?: continue
                        val appId = o.optString("app_id")
                        val acct = o.optString("account_id")
                        v3List.add(
                            GameSummary(
                                system = "steam",
                                profile = acct,
                                gameId = appId,
                                title = ctx.getString(R.string.android_steam_app_title, appId),
                                cn = 0L,
                                updatedAt = 0L,
                                deviceName = ctx.getString(R.string.android_cloud_v3_label),
                                platform = "windows",
                                fileCount = 0,
                                isV3 = true
                            )
                        )
                    }
                }
                games = v3List
                if (v3List.isNotEmpty()) persistGamesCache(activeProvider, v3List)
            } else if (kind == "v4") {
                // Load v4 games (1-GET via registry.json catalog)
                val lg = client.listGames(activeProvider)
                val gArr = lg.optJSONArray("games")
                val v4List = mutableListOf<GameSummary>()
                if (gArr != null) {
                    for (i in 0 until gArr.length()) {
                        val o = gArr.optJSONObject(i) ?: continue
                        val gid = o.optString("game_id")
                        val sys = o.optString("system")
                        val title = o.optString("title").ifBlank {
                            if (sys == "steam") ctx.getString(R.string.android_steam_app_title, gid)
                            else "${sys.replaceFirstChar { it.uppercase() }} $gid"
                        }
                        v4List.add(
                            GameSummary(
                                system = sys,
                                profile = o.optString("profile"),
                                gameId = gid,
                                title = title,
                                cn = o.optLong("cn", 0L),
                                updatedAt = o.optLong("updated_at", 0L),
                                deviceName = o.optString("device_name"),
                                platform = o.optString("platform"),
                                fileCount = o.optInt("file_count", 0)
                            )
                        )
                    }
                }
                games = v4List.sortedByDescending { it.updatedAt }
                persistGamesCache(activeProvider, games)

                // Load registry profiles
                val regRes = client.getRegistry(activeProvider)
                val profsObj = regRes.optJSONObject("registry")?.optJSONObject("profiles")
                val rows = mutableListOf<CloudProfileRow>()
                if (profsObj != null) {
                    val keys = profsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val po = profsObj.optJSONObject(k) ?: continue
                        val dm = mutableMapOf<String, String>()
                        val dObj = po.optJSONObject("device_local_ids")
                        if (dObj != null) {
                            val dk = dObj.keys()
                            while (dk.hasNext()) {
                                val dKey = dk.next()
                                dm[dKey] = dObj.optString(dKey)
                            }
                        }
                        rows.add(
                            CloudProfileRow(
                                system = po.optString("system"),
                                profileId = po.optString("profile_id"),
                                displayName = po.optString("display_name"),
                                mappedDevices = dm
                            )
                        )
                    }
                }
                cloudProfiles = rows
                // Load playtime & achievements stats.json across ALL systems/profiles
                val profilePairs = linkedSetOf<Pair<String, String>>()
                rows.forEach { if (it.system.isNotBlank() && it.profileId.isNotBlank()) profilePairs.add(it.system to it.profileId) }
                v4List.forEach { if (it.system.isNotBlank() && it.profile.isNotBlank()) profilePairs.add(it.system to it.profile) }
                v3Accounts.firstOrNull()?.takeIf { it.isNotBlank() }?.let { profilePairs.add("steam" to it) }

                val mergedStatsJson = org.json.JSONObject()
                val mergedStatsMap = mutableMapOf<String, AppStatsSummary>()
                for ((sys, profId) in profilePairs) {
                    val stRes = client.getProfileStats(sys, profId, activeProvider)
                    val stObj = stRes.optJSONObject("stats")
                    if (stRes.optBoolean("found", false) && stObj != null) {
                        val parsed = parseProfileStatsMap(stObj)
                        mergedStatsMap.putAll(parsed)
                        val kIt = stObj.keys()
                        while (kIt.hasNext()) {
                            val k = kIt.next()
                            mergedStatsJson.put(k, stObj.opt(k))
                        }
                    }
                }
                if (mergedStatsMap.isNotEmpty()) {
                    statsByApp = mergedStatsMap
                    client.saveCachedStatsJson(activeProvider, mergedStatsJson)
                }
            }
            isBusy = false
        }
    }

    // Lazy-load activity ONLY when user visits the Stats tab (saves API calls on startup!)
    LaunchedEffect(activeTab, cloudProfiles) {
        if (activeTab == MainTab.Stats && formatKind == "v4" && cloudProfiles.isNotEmpty() && activityRows.isEmpty()) {
            val year = Calendar.getInstance().get(Calendar.YEAR)
            val actList = mutableListOf<ActivityRow>()
            for (prof in cloudProfiles) {
                val actRes = client.getActivity(prof.system, prof.profileId, year, activeProvider)
                val sArr = actRes.optJSONObject("activity")?.optJSONArray("sessions") ?: continue
                for (i in 0 until sArr.length()) {
                    val so = sArr.optJSONObject(i) ?: continue
                    actList.add(
                        ActivityRow(
                            gameId = so.optString("game"),
                            startTs = so.optLong("start"),
                            endTs = so.optLong("end"),
                            platform = so.optString("platform"),
                            source = so.optString("source")
                        )
                    )
                }
            }
            activityRows = actList
        }
    }

    LaunchedEffect(activeProvider) { refreshAll() }

    // Startup popup for Notifications & Battery Optimization (dismissible so users are never locked out)
    if ((!notifGranted || !batteryOk) && !permissionStepDismissed) {
        AlertDialog(
            onDismissRequest = { permissionStepDismissed = true },
            icon = { Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.android_permissions_required_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.android_permissions_required_desc),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            if (notifGranted) Icons.Default.CheckCircle else Icons.Default.NotificationsActive,
                            contentDescription = null,
                            tint = if (notifGranted) Color(0xFF22C55E) else Color(0xFFF59E0B)
                        )
                        Text(stringResource(R.string.android_perm_notifications_desc), style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            if (batteryOk) Icons.Default.CheckCircle else Icons.Default.BatteryChargingFull,
                            contentDescription = null,
                            tint = if (batteryOk) Color(0xFF22C55E) else Color(0xFFF59E0B)
                        )
                        Text(stringResource(R.string.android_perm_battery_desc), style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(
                        onClick = { openAppSettings(ctx) },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.android_open_app_settings))
                    }
                }
            },
            confirmButton = {
                if (!notifGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Button(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                        Text(stringResource(R.string.android_enable_notifications))
                    }
                } else if (!batteryOk) {
                    Button(onClick = {
                        requestIgnoreBatteryOptimizations(ctx)
                        batteryOk = isIgnoringBatteryOptimizations(ctx)
                    }) {
                        Text(stringResource(R.string.android_disable_battery_opt))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    permissionStepDismissed = true
                }) { Text(stringResource(R.string.android_later)) }
            }
        )
    }

    // Effective v3 -> v4 migration popup
    if (showV3Dialog && notifGranted && batteryOk) {
        val isResume = formatKind == "migration_in_progress"
        AlertDialog(
            onDismissRequest = { /* Encourage completing migration */ },
            icon = { Icon(Icons.Default.CloudSync, contentDescription = null, tint = Color(0xFFF59E0B)) },
            title = { Text(if (isResume) stringResource(R.string.android_resume_v4_title) else stringResource(R.string.android_v3_detected_title)) },
            text = {
                Text(
                    if (isResume) {
                        stringResource(R.string.android_resume_v4_desc)
                    } else {
                        stringResource(R.string.android_v3_detected_desc)
                    }
                )
            },
            confirmButton = {
                Button(onClick = {
                    showV3Dialog = false
                    val acct = v3Accounts.firstOrNull() ?: ""
                    MigrationRunner.startMigration(ctx, activeProvider, acct) {
                        refreshAll()
                    }
                }) { Text(if (isResume) stringResource(R.string.android_resume_v4_btn) else stringResource(R.string.android_upgrade_to_v4_btn)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    showV3Dialog = false
                    setStatus(ctx.getString(R.string.android_v4_required_toast), error = true)
                }) { Text(stringResource(R.string.android_not_now)) }
            }
        )
    }

    if (showConnectionStatusDialog) {
        AlertDialog(
            onDismissRequest = { showConnectionStatusDialog = false },
            icon = {
                Icon(
                    imageVector = when {
                        !isAuthenticated -> Icons.Default.CloudOff
                        formatKind == "v4" -> Icons.Default.CloudDone
                        else -> Icons.Default.CloudSync
                    },
                    contentDescription = null,
                    tint = when {
                        !isAuthenticated || formatKind == "error" -> Color(0xFFEF4444)
                        formatKind == "v4" -> Color(0xFF22C55E)
                        else -> Color(0xFFF59E0B)
                    }
                )
            },
            title = { Text(stringResource(R.string.android_cloud_status_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.android_provider_label, activeProvider.uppercase()), fontWeight = FontWeight.SemiBold)
                    Text(
                        stringResource(
                            R.string.android_status_line,
                            if (isAuthenticated) stringResource(R.string.android_status_connected)
                            else stringResource(R.string.android_status_disconnected)
                        )
                    )
                    Text(stringResource(R.string.android_format_line, formatKind.uppercase()))
                    Text(stringResource(R.string.android_device_line, client.deviceName), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        stringResource(R.string.android_change_provider_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showConnectionStatusDialog = false }) { Text(stringResource(R.string.android_close)) }
            }
        )
    }

    if (showProviderDialog) {
        ProviderSetupDialog(
            currentProvider = activeProvider,
            isAuthenticated = isAuthenticated,
            initialMode = providerDialogInitialMode,
            lockedToSingleProvider = providerDialogLocked,
            initialGDriveClientId = oauth.getCustomGDriveClientId(),
            initialGDriveClientSecret = oauth.getCustomGDriveClientSecret(),
            initialR2 = oauth.loadR2Credentials(),
            initialS3 = oauth.loadS3Credentials(),
            initialWebDav = oauth.loadWebDavCredentials(),
            onDismiss = { showProviderDialog = false },
            onSelectGDrive = { customCid, customSecret ->
                showProviderDialog = false
                oauth.saveCustomGDriveOAuth(customCid, customSecret)
                client.setActiveProvider("gdrive")
                activeProvider = "gdrive"
                scope.launch {
                    isBusy = true
                    setStatus(ctx.getString(R.string.android_opening_gdrive_login))
                    val r = oauth.authorizeOAuth("gdrive")
                    r.fold(
                        onSuccess = { setStatus(it, error = false) },
                        onFailure = { setStatus(ctx.getString(R.string.android_login_error, it.message ?: ""), error = true) }
                    )
                    refreshAll()
                }
            },
            onSelectOAuth = { prov ->
                showProviderDialog = false
                client.setActiveProvider(prov)
                activeProvider = prov
                scope.launch {
                    isBusy = true
                    setStatus(ctx.getString(R.string.android_opening_provider_login, prov.uppercase()))
                    val r = oauth.authorizeOAuth(prov)
                    r.fold(
                        onSuccess = { setStatus(it, error = false) },
                        onFailure = { setStatus(ctx.getString(R.string.android_login_error, it.message ?: ""), error = true) }
                    )
                    refreshAll()
                }
            },
            onSaveR2 = { acct, key, secret, bucket, endpoint ->
                showProviderDialog = false
                oauth.saveR2Credentials(acct, key, secret, bucket, endpoint)
                client.setActiveProvider("r2")
                activeProvider = "r2"
                setStatus(ctx.getString(R.string.android_r2_saved))
                refreshAll()
            },
            onSaveS3 = { endpoint, region, bucket, key, secret, prefix ->
                showProviderDialog = false
                oauth.saveS3Credentials(endpoint, region, bucket, key, secret, prefix)
                client.setActiveProvider("s3")
                activeProvider = "s3"
                setStatus(ctx.getString(R.string.android_s3_saved))
                refreshAll()
            },
            onSaveWebDav = { url, user, pass ->
                showProviderDialog = false
                oauth.saveWebDavCredentials(url, user, pass)
                client.setActiveProvider("webdav")
                activeProvider = "webdav"
                setStatus(ctx.getString(R.string.android_web_dav_saved))
                refreshAll()
            }
        )
    }

    // If a game is selected, show the full Game Detail Screen
    val currentDetail = selectedGame
    if (currentDetail != null) {
        GameDetailScreen(
            game = currentDetail,
            client = client,
            activeProvider = activeProvider,
            sessions = activityRows.filter { it.gameId == currentDetail.gameId },
            appStats = statsByApp[currentDetail.gameId],
            onBack = { selectedGame = null }
        )
        return
    }

    val settingsBadge = pendingApps.size + limboProfiles.size +
        (if (!batteryOk) 1 else 0) + (if (!notifGranted) 1 else 0)

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                title = {
                    Column {
                        Text("CloudRedirect", fontWeight = FontWeight.Bold)
                        Text(
                            text = if (isAuthenticated) "${activeProvider.uppercase()} • ${formatKind.uppercase()}"
                            else stringResource(R.string.android_status_disconnected),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    val cloudColor = when {
                        !isAuthenticated || formatKind == "error" -> Color(0xFFEF4444)
                        formatKind == "v4" -> Color(0xFF22C55E)
                        else -> Color(0xFFF59E0B)
                    }
                    val cloudIcon = when {
                        !isAuthenticated -> Icons.Default.CloudOff
                        formatKind == "v4" -> Icons.Default.CloudDone
                        else -> Icons.Default.CloudSync
                    }
                    IconButton(onClick = { showConnectionStatusDialog = true }) {
                        Icon(
                            imageVector = cloudIcon,
                            contentDescription = stringResource(R.string.android_cloud_status_desc),
                            tint = cloudColor
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                MainTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = activeTab == tab,
                        onClick = { activeTab = tab },
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (tab == MainTab.Settings && settingsBadge > 0) {
                                        Badge { Text(settingsBadge.toString()) }
                                    }
                                }
                            ) {
                                Icon(
                                    imageVector = when (tab) {
                                        MainTab.Games -> Icons.Default.SportsEsports
                                        MainTab.Stats -> Icons.Default.BarChart
                                        MainTab.Settings -> Icons.Default.Settings
                                    },
                                    contentDescription = stringResource(tab.labelRes)
                                )
                            }
                        },
                        label = { Text(stringResource(tab.labelRes)) }
                    )
                }
            }
        }
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = isBusy,
            onRefresh = { refreshAll() },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
            ) {
                val isStillV3 = (formatKind == "v3" || formatKind == "migration_in_progress")
                if (migrationState.running || (migrationState.paused && isStillV3) || migrationState.finishedOk != null) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = when {
                                migrationState.paused && isStillV3 -> Color(0xFF2D2310)
                                migrationState.finishedOk == false -> Color(0xFF3B1518)
                                migrationState.finishedOk == true -> Color(0xFF0E2F1F)
                                else -> MaterialTheme.colorScheme.primaryContainer
                            }
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = migrationState.message.ifBlank { stringResource(R.string.android_migrating_title) },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                if (migrationState.running) {
                                    Text("${migrationState.percent}%", fontWeight = FontWeight.Bold)
                                } else {
                                    IconButton(onClick = { MigrationRunner.clearResult() }, modifier = Modifier.size(24.dp)) {
                                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.android_close), modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                            if (migrationState.running) {
                                if (migrationState.total > 0) {
                                    LinearProgressIndicator(
                                        progress = { migrationState.percent / 100f },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                                    OutlinedButton(
                                        enabled = !migrationState.pausing,
                                        onClick = { MigrationRunner.pauseMigration() }
                                    ) {
                                        Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(if (migrationState.pausing) stringResource(R.string.android_pausing) else stringResource(R.string.android_pause))
                                    }
                                }
                            } else if (migrationState.paused && isStillV3) {
                                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                                    Button(onClick = {
                                        val acct = v3Accounts.firstOrNull() ?: ""
                                        MigrationRunner.startMigration(ctx, activeProvider, acct) { refreshAll() }
                                    }) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.android_resume_v4_btn))
                                    }
                                }
                            }
                        }
                    }
                } else if (isAuthenticated && isStillV3) {
                    // Dedicated standalone migration button, shown ONLY while cloud is on v3 / migration_in_progress
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2332)),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(Icons.Default.CloudSync, contentDescription = null, tint = Color(0xFFF59E0B))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (formatKind == "migration_in_progress") stringResource(R.string.android_transfer_pending_title)
                                    else stringResource(R.string.android_cloud_v3_format_title),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = stringResource(R.string.android_safe_copy_v4_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Button(onClick = {
                                val acct = v3Accounts.firstOrNull() ?: ""
                                MigrationRunner.startMigration(ctx, activeProvider, acct) { refreshAll() }
                            }) {
                                Text(if (formatKind == "migration_in_progress") stringResource(R.string.android_resume_v4_btn) else stringResource(R.string.android_migrate_to_v4))
                            }
                        }
                    }
                }
                if (statusMessage.isNotBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isErrorBanner) Color(0xFF3B1518) else MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(statusMessage, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            IconButton(onClick = { statusMessage = "" }, modifier = Modifier.size(24.dp)) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.android_close), modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                when (activeTab) {
                    MainTab.Games -> GamesTab(
                        isAuthenticated = isAuthenticated,
                        formatKind = formatKind,
                        showV3Banner = false,
                        batteryOk = batteryOk,
                        notifGranted = notifGranted,
                        pendingAppsCount = pendingApps.size,
                        limboCount = limboProfiles.size,
                        games = games,
                        onOpenProvider = {
                            providerDialogInitialMode = "menu"
                            providerDialogLocked = false
                            showProviderDialog = true
                        },
                        onRequestBattery = {
                            requestIgnoreBatteryOptimizations(ctx)
                            batteryOk = isIgnoringBatteryOptimizations(ctx)
                        },
                        onRequestNotif = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                        onGoSettings = { activeTab = MainTab.Settings },
                        onDismissV3Banner = { },
                        onMigrateV3 = { showV3Dialog = true },
                        onInitV4 = {
                            scope.launch {
                                isBusy = true
                                val r = client.initV4(activeProvider)
                                setStatus(
                                    if (r.optBoolean("success")) ctx.getString(R.string.android_cloud_v4_initialized) else ctx.getString(R.string.android_error_prefix, r.optString("error")),
                                    error = !r.optBoolean("success")
                                )
                                refreshAll()
                            }
                        },
                        onSelectGame = { selectedGame = it }
                    )

                    MainTab.Stats -> StatsTab(
                        deviceName = client.deviceName,
                        sessions = activityRows,
                        statsByApp = statsByApp,
                        gameCount = games.size
                    )

                    MainTab.Settings -> SettingsTab(
                        activeProvider = activeProvider,
                        isAuthenticated = isAuthenticated,
                        formatKind = formatKind,
                        notifGranted = notifGranted,
                        batteryOk = batteryOk,
                        cloudProfiles = cloudProfiles,
                        limboProfiles = limboProfiles,
                        pendingApps = pendingApps,
                        approvedApps = approvedApps,
                        blockedApps = blockedApps,
                        wifiOnlyLargeFiles = client.wifiOnlyLargeFiles,
                        onToggleWifiOnly = { enabled -> client.wifiOnlyLargeFiles = enabled },
                        onConfigureProvider = {
                            providerDialogInitialMode = when (activeProvider.lowercase()) {
                                "gdrive", "r2", "s3", "webdav", "onedrive" -> activeProvider.lowercase()
                                else -> "menu"
                            }
                            providerDialogLocked = (providerDialogInitialMode != "menu")
                            showProviderDialog = true
                        },
                        onTransferProvider = {
                            providerDialogInitialMode = "menu"
                            providerDialogLocked = false
                            showProviderDialog = true
                        },
                        onImportMissingV3 = {
                            val steamAcct = v3Accounts.firstOrNull()
                                ?: cloudProfiles.firstOrNull { it.system == "steam" }?.profileId
                                ?: games.firstOrNull { it.system == "steam" }?.profile
                                ?: ""
                            if (steamAcct.isNotBlank()) {
                                MigrationRunner.startMigration(ctx, activeProvider, steamAcct) { refreshAll() }
                            } else {
                                scope.launch {
                                    isBusy = true
                                    client.listGames(activeProvider, forceRescan = true)
                                    refreshAll()
                                }
                            }
                        },
                        onMigrateV3 = {
                            val acct = v3Accounts.firstOrNull() ?: ""
                            MigrationRunner.startMigration(ctx, activeProvider, acct) { refreshAll() }
                        },
                        onRequestNotif = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                        onRequestBattery = {
                            requestIgnoreBatteryOptimizations(ctx)
                            batteryOk = isIgnoringBatteryOptimizations(ctx)
                        },
                        onAssignLimbo = { limbo, cloudProf, displayName ->
                            scope.launch {
                                isBusy = true
                                val res = client.assignPendingProfile(
                                    system = limbo.system,
                                    localProfileId = limbo.localProfileId,
                                    cloudProfileId = cloudProf,
                                    displayName = displayName,
                                    provider = activeProvider
                                )
                                setStatus(
                                    if (res.optBoolean("success")) ctx.getString(R.string.android_profile_linked, res.optInt("flushed_games").toString())
                                    else ctx.getString(R.string.android_error_prefix, res.optString("error")),
                                    error = !res.optBoolean("success")
                                )
                                refreshAll()
                            }
                        },
                        onRenameProfile = { prof, newName ->
                            scope.launch {
                                isBusy = true
                                val res = client.renameProfile(prof.system, prof.profileId, newName, activeProvider)
                                setStatus(
                                    if (res.optBoolean("success")) ctx.getString(R.string.android_profile_renamed, newName)
                                    else ctx.getString(R.string.android_rename_error, res.optString("error")),
                                    error = !res.optBoolean("success")
                                )
                                refreshAll()
                            }
                        },
                        onApproveApp = { req ->
                            AppApprovalStore.approveApp(ctx, req, setOf("*"))
                            refreshAll()
                        },
                        onRejectApp = { req ->
                            AppApprovalStore.blockApp(ctx, req.packageName, req.appLabel, req.certSha256)
                            refreshAll()
                        },
                        onRevokeApp = { app ->
                            AppApprovalStore.revokeApproved(ctx, app.packageName)
                            refreshAll()
                        },
                        onBlockApprovedApp = { app ->
                            AppApprovalStore.blockApp(ctx, app.packageName, app.appLabel, app.certSha256)
                            refreshAll()
                        },
                        onUnblockApp = { blocked ->
                            AppApprovalStore.unblockApp(ctx, blocked.packageName)
                            refreshAll()
                        },
                        onApproveBlockedApp = { blocked ->
                            AppApprovalStore.approveApp(
                                ctx,
                                PendingAppRequest(blocked.packageName, blocked.appLabel, blocked.certSha256, "*", System.currentTimeMillis() / 1000L),
                                setOf("*")
                            )
                            refreshAll()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun GamesTab(
    isAuthenticated: Boolean,
    formatKind: String,
    showV3Banner: Boolean,
    batteryOk: Boolean,
    notifGranted: Boolean,
    pendingAppsCount: Int,
    limboCount: Int,
    games: List<GameSummary>,
    onOpenProvider: () -> Unit,
    onRequestBattery: () -> Unit,
    onRequestNotif: () -> Unit,
    onGoSettings: () -> Unit,
    onDismissV3Banner: () -> Unit,
    onMigrateV3: () -> Unit,
    onInitV4: () -> Unit,
    onSelectGame: (GameSummary) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var filterSystem by remember { mutableStateOf("all") }

    val filteredGames = remember(games, query, filterSystem) {
        games.filter { g ->
            (filterSystem == "all" || g.system == filterSystem) &&
                (query.isBlank() || g.title.contains(query, ignoreCase = true) || g.gameId.contains(query, ignoreCase = true))
        }
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        // Contextual permission prompt if battery optimization or notifications aren't configured
        if (!batteryOk || !notifGranted) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.android_recommended_perms_title), fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.android_recommended_perms_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!batteryOk) {
                                Button(onClick = onRequestBattery) { Text(stringResource(R.string.android_exempt_battery)) }
                            }
                            if (!notifGranted) {
                                OutlinedButton(onClick = onRequestNotif) { Text(stringResource(R.string.android_notifications)) }
                            }
                        }
                    }
                }
            }
        }

        // Contextual action alerts (pending app approval / limbo profile)
        if (pendingAppsCount > 0 || limboCount > 0) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().clickable { onGoSettings() }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.android_actions_required), fontWeight = FontWeight.Bold)
                            val parts = buildList {
                                if (pendingAppsCount > 0) add(stringResource(R.string.android_pending_apps_count, pendingAppsCount.toString()))
                                if (limboCount > 0) add(stringResource(R.string.android_limbo_profiles_count, limboCount.toString()))
                            }
                            Text(parts.joinToString(" • "), style = MaterialTheme.typography.bodySmall)
                        }
                        Icon(Icons.Default.ChevronRight, contentDescription = null)
                    }
                }
            }
        }

        // Non-intrusive v3 -> v4 banner (never loops!)
        if (showV3Banner) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2D2310)),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.android_v3_detected_title), fontWeight = FontWeight.Bold, color = Color(0xFFFBBF24))
                        Text(
                            stringResource(R.string.android_v3_banner_desc),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onMigrateV3) { Text(stringResource(R.string.android_upgrade_to_v4_btn)) }
                            TextButton(onClick = onDismissV3Banner) { Text(stringResource(R.string.android_later)) }
                        }
                    }
                }
            }
        }

        if (!isAuthenticated) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.android_welcome_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.android_welcome_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = onOpenProvider) { Text(stringResource(R.string.android_connect_cloud_provider)) }
                    }
                }
            }
        } else if (formatKind == "empty") {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.android_cloud_ready_for_v4), fontWeight = FontWeight.Bold)
                        Button(onClick = onInitV4) { Text(stringResource(R.string.android_init_v4_structure)) }
                    }
                }
            }
        } else {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.android_search_game_or_id)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                val allLabel = stringResource(R.string.android_filter_all)
                val systemChips = remember(games, allLabel) {
                    val base = linkedMapOf("all" to allLabel)
                    val known = games.map { it.system.lowercase() }.filter { it.isNotBlank() }.distinct().sorted()
                    if (known.isEmpty()) {
                        base["steam"] = "Steam"
                        base["switch"] = "Switch"
                    } else {
                        known.forEach { sys ->
                            base[sys] = when (sys) {
                                "steam" -> "Steam"
                                "switch" -> "Switch"
                                "switch2" -> "Switch 2"
                                "ps2" -> "PS2"
                                "psp" -> "PSP"
                                else -> sys.replaceFirstChar { it.uppercase() }
                            }
                        }
                    }
                    base.toList()
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(systemChips, key = { it.first }) { (id, label) ->
                        FilterChip(
                            selected = filterSystem == id,
                            onClick = { filterSystem = id },
                            label = { Text(label) }
                        )
                    }
                }
            }

            if (filteredGames.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.android_no_games_yet_title), fontWeight = FontWeight.SemiBold)
                            Text(
                                stringResource(R.string.android_no_games_yet_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(filteredGames, key = { "${it.system}/${it.profile}/${it.gameId}" }) { game ->
                    val cardCtx = LocalContext.current
                    var resolvedTitle by remember(game.system, game.gameId, game.title) {
                        mutableStateOf(
                            if (game.system == "steam") {
                                SteamMetadataStore.getCachedTitle(cardCtx, game.gameId) ?: game.title
                            } else game.title
                        )
                    }
                    var coverBitmap by remember(game.system, game.gameId) {
                        mutableStateOf(
                            if (game.system == "steam") SteamMetadataStore.getCachedBitmap(cardCtx, game.gameId) else null
                        )
                    }
                    LaunchedEffect(game.system, game.gameId) {
                        if (game.system == "steam" && (coverBitmap == null || resolvedTitle.startsWith("Steam App "))) {
                            val meta = SteamMetadataStore.fetchIfMissing(cardCtx, game.gameId)
                            if (meta.name.isNotBlank()) resolvedTitle = meta.name
                            SteamMetadataStore.getCachedBitmap(cardCtx, game.gameId)?.let { coverBitmap = it }
                        }
                    }

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().clickable {
                            onSelectGame(game.copy(title = resolvedTitle))
                        }
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            val bmp = coverBitmap
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = resolvedTitle,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .width(88.dp)
                                        .height(42.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                )
                            } else {
                                val sysLower = game.system.lowercase()
                                val badgeText = when (sysLower) {
                                    "switch" -> "SW"
                                    "steam" -> "ST"
                                    else -> game.system.take(2).uppercase().ifBlank { "??" }
                                }
                                val badgeBg = when (sysLower) {
                                    "switch" -> Color(0xFF451A1A)
                                    "steam" -> Color(0xFF102A43)
                                    else -> Color(0xFF1E1B4B)
                                }
                                val badgeFg = when (sysLower) {
                                    "switch" -> Color(0xFFFCA5A5)
                                    "steam" -> Color(0xFF7DD3FC)
                                    else -> Color(0xFFC4B5FD)
                                }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(badgeBg)
                                ) {
                                    Text(
                                        text = badgeText,
                                        fontWeight = FontWeight.Bold,
                                        color = badgeFg
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = resolvedTitle,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = buildString {
                                        append(game.system.uppercase())
                                        append(" • ")
                                        if (game.isV3) append(stringResource(R.string.android_format_v3))
                                        else {
                                            append(stringResource(R.string.android_game_cn_files, game.cn.toString(), game.fileCount.toString()))
                                            if (game.deviceName.isNotBlank()) append(" • ${game.deviceName}")
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GameDetailScreen(
    game: GameSummary,
    client: V4CloudClient,
    activeProvider: String,
    sessions: List<ActivityRow>,
    appStats: AppStatsSummary?,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var subTab by remember { mutableStateOf(0) }
    var snapshots by remember { mutableStateOf<List<SnapshotRow>>(emptyList()) }
    var headCn by remember { mutableStateOf(game.cn) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var conflictReason by remember { mutableStateOf<String?>(null) }
    var rollbackConfirmSnap by remember { mutableStateOf<SnapshotRow?>(null) }

    fun loadTimeline() {
        if (game.isV3) return
        scope.launch {
            busy = true
            val r = client.fetchState(game.system, game.profile, game.gameId, activeProvider)
            if (r.optBoolean("found", false)) {
                val st = r.optJSONObject("state")
                headCn = st?.optLong("cn", game.cn) ?: game.cn
                val sArr = st?.optJSONArray("recent_snapshots")
                val list = mutableListOf<SnapshotRow>()
                if (sArr != null) {
                    for (i in 0 until sArr.length()) {
                        val so = sArr.optJSONObject(i) ?: continue
                        list.add(
                            SnapshotRow(
                                cn = so.optLong("cn"),
                                parentCn = so.optLong("parent_cn"),
                                ts = so.optLong("ts"),
                                deviceName = so.optString("device_name"),
                                platform = so.optString("platform"),
                                source = so.optString("source"),
                                pinned = so.optBoolean("pinned"),
                                note = so.optString("note"),
                                fileCount = so.optInt("file_count"),
                                totalBytes = so.optLong("total_bytes")
                            )
                        )
                    }
                }
                snapshots = list
            }
            busy = false
        }
    }

    val localManualDir = remember(game.system, game.profile, game.gameId) {
        File(client.v4LocalRoot, "manual_saves/${game.system}/${game.profile}/${game.gameId}").apply { mkdirs() }
    }

    fun performPull() {
        scope.launch {
            busy = true
            val r = client.pullGame(game.system, game.profile, game.gameId, localManualDir, activeProvider)
            msg = if (r.optBoolean("success")) {
                ctx.getString(
                    R.string.android_pull_completed,
                    r.optLong("cloud_cn").toString(),
                    r.optInt("downloaded_blobs").toString(),
                    r.optInt("skipped_unchanged").toString()
                )
            } else {
                ctx.getString(R.string.android_pull_error, r.optString("error"))
            }
            loadTimeline()
            busy = false
        }
    }

    fun performPush(force: Boolean = false) {
        scope.launch {
            busy = true
            val r = client.pushGame(
                system = game.system,
                profile = game.profile,
                gameId = game.gameId,
                localSaveDir = localManualDir,
                source = "manual",
                note = if (force) ctx.getString(R.string.android_push_manual_conflict) else ctx.getString(R.string.android_push_manual_android),
                force = force,
                provider = activeProvider
            )
            if (r.optBoolean("success")) {
                conflictReason = null
                msg = ctx.getString(R.string.android_push_completed, r.optLong("new_cn").toString())
                loadTimeline()
            } else if (r.optBoolean("guardrail_triggered", false)) {
                conflictReason = r.optString("error", ctx.getString(R.string.android_diff_detected))
            } else {
                msg = ctx.getString(R.string.android_push_error, r.optString("error"))
            }
            busy = false
        }
    }

    val exportZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                val pullR = client.pullGame(game.system, game.profile, game.gameId, localManualDir, activeProvider)
                if (!pullR.optBoolean("success")) {
                    msg = ctx.getString(R.string.android_export_error, pullR.optString("error"))
                    busy = false
                    return@launch
                }
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openOutputStream(uri)?.use { os ->
                            ZipOutputStream(os).use { zos ->
                                val basePath = localManualDir.canonicalPath
                                localManualDir.walkTopDown().filter { it.isFile }.forEach { f ->
                                    val rel = f.canonicalPath.removePrefix(basePath).trimStart(File.separatorChar).replace('\\', '/')
                                    zos.putNextEntry(ZipEntry(rel))
                                    FileInputStream(f).use { it.copyTo(zos) }
                                    zos.closeEntry()
                                }
                            }
                        }
                        true
                    }.getOrDefault(false)
                }
                msg = if (ok) ctx.getString(R.string.android_export_zip_done) else ctx.getString(R.string.android_export_zip_error)
                busy = false
            }
        }
    }

    val importZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                val extracted = withContext(Dispatchers.IO) {
                    runCatching {
                        localManualDir.deleteRecursively()
                        localManualDir.mkdirs()
                        val canonicalDest = localManualDir.canonicalPath + File.separator
                        var count = 0
                        ctx.contentResolver.openInputStream(uri)?.use { ins ->
                            ZipInputStream(ins).use { zis ->
                                var entry = zis.nextEntry
                                while (entry != null) {
                                    if (!entry.isDirectory) {
                                        val outFile = File(localManualDir, entry.name)
                                        if (outFile.canonicalPath.startsWith(canonicalDest)) {
                                            outFile.parentFile?.mkdirs()
                                            FileOutputStream(outFile).use { zis.copyTo(it) }
                                            count++
                                        }
                                    }
                                    zis.closeEntry()
                                    entry = zis.nextEntry
                                }
                            }
                        }
                        count
                    }.getOrDefault(0)
                }
                if (extracted > 0) {
                    performPush(force = false)
                } else {
                    msg = ctx.getString(R.string.android_import_zip_empty)
                    busy = false
                }
            }
        }
    }

    if (rollbackConfirmSnap != null) {
        val snap = rollbackConfirmSnap!!
        AlertDialog(
            onDismissRequest = { rollbackConfirmSnap = null },
            title = { Text(stringResource(R.string.android_rollback_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.android_rollback_confirm_desc,
                        snap.cn.toString(),
                        formatTs(snap.ts, stringResource(R.string.android_never))
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                Button(onClick = {
                    rollbackConfirmSnap = null
                    scope.launch {
                        busy = true
                        val tmpDir = File(ctx.cacheDir, "rb_${game.gameId}")
                        withContext(Dispatchers.IO) {
                            tmpDir.deleteRecursively()
                            tmpDir.mkdirs()
                        }
                        val r = client.rollbackGame(game.system, game.profile, game.gameId, snap.cn, tmpDir, activeProvider)
                        msg = if (r.optBoolean("success")) ctx.getString(R.string.android_restored_cn, snap.cn.toString(), r.optLong("new_cn").toString())
                        else ctx.getString(R.string.android_rollback_error, r.optString("error"))
                        loadTimeline()
                    }
                }) { Text(stringResource(R.string.android_restore)) }
            },
            dismissButton = {
                TextButton(onClick = { rollbackConfirmSnap = null }) { Text(stringResource(R.string.android_cancel)) }
            }
        )
    }

    if (conflictReason != null) {
        AlertDialog(
            onDismissRequest = { conflictReason = null },
            title = { Text(stringResource(R.string.android_conflict_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.android_conflict_desc),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        conflictReason.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFF59E0B)
                    )
                    Text(
                        stringResource(R.string.android_conflict_choose),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(onClick = { performPush(force = true) }) { Text(stringResource(R.string.android_use_local)) }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    conflictReason = null
                    performPull()
                }) { Text(stringResource(R.string.android_use_cloud)) }
            }
        )
    }

    LaunchedEffect(game) { loadTimeline() }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.android_back))
                    }
                },
                title = {
                    Column {
                        Text(game.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                        Text("${game.system.uppercase()} • ${game.gameId} • CN #$headCn", style = MaterialTheme.typography.labelSmall)
                    }
                }
            )
        }
    ) { padding ->
        val detailCover = remember(game.system, game.gameId) {
            if (game.system == "steam") SteamMetadataStore.getCachedBitmap(ctx, game.gameId) else null
        }
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (detailCover != null) {
                Image(
                    bitmap = detailCover.asImageBitmap(),
                    contentDescription = game.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                )
            }
            TabRow(selectedTabIndex = subTab, containerColor = MaterialTheme.colorScheme.surface) {
                Tab(selected = subTab == 0, onClick = { subTab = 0 }, text = { Text(stringResource(R.string.android_tab_saves)) })
                Tab(selected = subTab == 1, onClick = { subTab = 1 }, text = { Text(stringResource(R.string.android_tab_achievements)) })
                Tab(selected = subTab == 2, onClick = { subTab = 2 }, text = { Text(stringResource(R.string.android_tab_playtime)) })
            }
            if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (msg.isNotBlank()) {
                Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
            }

            when (subTab) {
                0 -> LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!game.isV3) {
                        item {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { performPull() },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                ) { Text(stringResource(R.string.android_pull), maxLines = 1, softWrap = false) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { performPush(force = false) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                ) { Text(stringResource(R.string.android_push), maxLines = 1, softWrap = false) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { exportZipLauncher.launch("${game.system}_${game.gameId}_saves.zip") },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                ) { Text(stringResource(R.string.android_export), maxLines = 1, softWrap = false) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { importZipLauncher.launch(arrayOf("application/zip")) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                ) { Text(stringResource(R.string.android_import), maxLines = 1, softWrap = false) }
                            }
                        }
                    }
                    if (game.isV3) {
                        item {
                            Text(stringResource(R.string.android_migrate_for_snapshots))
                        }
                    } else if (snapshots.isEmpty()) {
                        item { Text(stringResource(R.string.android_no_snapshots)) }
                    } else {
                        items(snapshots, key = { it.cn }) { snap ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text("CN #${snap.cn}" + if (snap.pinned) " ★" else "", fontWeight = FontWeight.Bold)
                                        Text(formatTs(snap.ts, stringResource(R.string.android_never)), style = MaterialTheme.typography.labelSmall)
                                    }
                                    Text(
                                        stringResource(R.string.android_snapshot_detail, snap.deviceName, snap.platform, snap.fileCount.toString(), (snap.totalBytes / 1024).toString()),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (snap.note.isNotBlank()) Text(snap.note, style = MaterialTheme.typography.labelSmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                                        OutlinedButton(
                                            enabled = !busy,
                                            onClick = {
                                                scope.launch {
                                                    busy = true
                                                    client.pinSnapshot(game.system, game.profile, game.gameId, snap.cn, !snap.pinned, activeProvider)
                                                    loadTimeline()
                                                }
                                            }
                                        ) { Text(if (snap.pinned) stringResource(R.string.android_unpin) else stringResource(R.string.android_pin)) }
                                        Button(
                                            enabled = !busy,
                                            onClick = { rollbackConfirmSnap = snap }
                                        ) { Text(stringResource(R.string.android_restore)) }
                                    }
                                }
                            }
                        }
                    }
                }
                1 -> {
                    val achs = appStats?.achievements.orEmpty()
                    if (achs.isEmpty()) {
                        Box(modifier = Modifier.fillMaxSize().padding(20.dp)) {
                            Text(
                                stringResource(R.string.android_no_achievements_game),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            item {
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(stringResource(R.string.android_unlocked_achievements), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text("${achs.size}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color(0xFF34D399))
                                    }
                                }
                            }
                            items(achs, key = { "${it.statId}:${it.bit}:${it.name}" }) { ach ->
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Default.EmojiEvents, contentDescription = null, tint = Color(0xFFFBBF24))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(ach.name, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                if (ach.unlockTime > 0L) stringResource(R.string.android_unlocked_at, formatTs(ach.unlockTime, stringResource(R.string.android_never))) else stringResource(R.string.android_unlocked),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                2 -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val sessionMins = sessions.sumOf { ((it.endTs - it.startTs) / 60L).coerceAtLeast(0L) }
                    val statsMins = appStats?.minutesForever ?: 0L
                    val totalMins = maxOf(statsMins, sessionMins)
                    val pcMins = (appStats?.windowsMinutes ?: 0L) + (appStats?.linuxMinutes ?: 0L) + (appStats?.macMinutes ?: 0L)
                    val androidMins = maxOf(
                        appStats?.androidMinutes ?: 0L,
                        sessions.filter { it.platform == "android" }.sumOf { ((it.endTs - it.startTs) / 60L).coerceAtLeast(0L) }
                    )
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(stringResource(R.string.android_total_playtime), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(stringResource(R.string.android_hours_minutes, (totalMins / 60).toString(), (totalMins % 60).toString()), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Text(
                                    stringResource(R.string.android_platform_breakdown, (pcMins / 60).toString(), (pcMins % 60).toString(), (androidMins / 60).toString(), (androidMins % 60).toString()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if ((appStats?.minutesTwoWeeks ?: 0L) > 0L) {
                                    val w2 = appStats!!.minutesTwoWeeks
                                    Text(
                                        stringResource(R.string.android_last_two_weeks, (w2 / 60).toString(), (w2 % 60).toString()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                if ((appStats?.lastPlayed ?: 0L) > 0L) {
                                    Text(
                                        stringResource(R.string.android_last_played, formatTs(appStats!!.lastPlayed, stringResource(R.string.android_never))),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    val devices = appStats?.perDevice.orEmpty().entries.sortedByDescending { it.value }
                    if (devices.isNotEmpty()) {
                        items(devices, key = { "dev_${it.key}" }) { (dev, mins) ->
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
                                Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(dev, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                    Text(stringResource(R.string.android_hours_minutes, (mins / 60).toString(), (mins % 60).toString()), fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    items(sessions.reversed(), key = { "sess_${it.startTs}_${it.endTs}_${it.platform}_${it.source}" }) { s ->
                        val d = ((s.endTs - s.startTs) / 60L).coerceAtLeast(1L)
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
                            Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${formatTs(s.startTs, stringResource(R.string.android_never))} • ${s.platform}", style = MaterialTheme.typography.bodySmall)
                                Text(stringResource(R.string.android_session_min, d.toString()), fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatsTab(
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

    // Group minutes by day index (last 84 days = 12 weeks GitHub-style heatmap)
    val todayDay = (System.currentTimeMillis() / 1000L) / 86400L
    val minsByDay = remember(sessions, statsByApp) {
        val m = mutableMapOf<Long, Long>()
        for (app in statsByApp.values) {
            for ((dayIdx, mins) in app.days) {
                m[dayIdx] = (m[dayIdx] ?: 0L) + mins
            }
        }
        for (s in sessions) {
            val day = s.startTs / 86400L
            m[day] = (m[day] ?: 0L) + ((s.endTs - s.startTs) / 60L).coerceAtLeast(1L)
        }
        m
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

@Composable
private fun SettingsTab(
    activeProvider: String,
    isAuthenticated: Boolean,
    formatKind: String,
    notifGranted: Boolean,
    batteryOk: Boolean,
    cloudProfiles: List<CloudProfileRow>,
    limboProfiles: List<PendingLimboProfile>,
    pendingApps: List<PendingAppRequest>,
    approvedApps: List<ApprovedApp>,
    blockedApps: List<BlockedApp>,
    wifiOnlyLargeFiles: Boolean,
    onToggleWifiOnly: (Boolean) -> Unit,
    onConfigureProvider: () -> Unit,
    onTransferProvider: () -> Unit,
    onImportMissingV3: () -> Unit,
    onMigrateV3: () -> Unit,
    onRequestNotif: () -> Unit,
    onRequestBattery: () -> Unit,
    onAssignLimbo: (PendingLimboProfile, String, String) -> Unit,
    onRenameProfile: (CloudProfileRow, String) -> Unit,
    onApproveApp: (PendingAppRequest) -> Unit,
    onRejectApp: (PendingAppRequest) -> Unit,
    onRevokeApp: (ApprovedApp) -> Unit,
    onBlockApprovedApp: (ApprovedApp) -> Unit,
    onUnblockApp: (BlockedApp) -> Unit,
    onApproveBlockedApp: (BlockedApp) -> Unit
) {
    var newProfTarget by remember { mutableStateOf<PendingLimboProfile?>(null) }
    var newProfName by remember { mutableStateOf("") }
    var selectedSystemForProfiles by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<CloudProfileRow?>(null) }
    var renameInput by remember { mutableStateOf("") }

    if (renameTarget != null) {
        val target = renameTarget!!
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.android_rename_profile)) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text(stringResource(R.string.android_new_name)) },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(
                    enabled = renameInput.isNotBlank(),
                    onClick = {
                        onRenameProfile(target, renameInput.trim())
                        renameTarget = null
                    }
                ) { Text(stringResource(R.string.android_save)) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(stringResource(R.string.android_cancel)) }
            }
        )
    }

    if (selectedSystemForProfiles != null) {
        val sysKey = selectedSystemForProfiles!!
        val sysProfs = cloudProfiles.filter { it.system.equals(sysKey, ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { selectedSystemForProfiles = null },
            title = { Text(stringResource(R.string.android_profiles_title, SystemIconStore.displayName(sysKey))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (sysProfs.isEmpty()) {
                        Text(stringResource(R.string.android_no_mapped_profiles), style = MaterialTheme.typography.bodySmall)
                    } else {
                        sysProfs.forEach { p ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(p.displayName, fontWeight = FontWeight.SemiBold)
                                        Text("ID: ${p.profileId}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        p.mappedDevices.forEach { (d, u) ->
                                            Text("• $d → ${u.take(12)}…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                    IconButton(onClick = {
                                        renameInput = p.displayName
                                        renameTarget = p
                                    }) {
                                        Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.android_rename_profile))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedSystemForProfiles = null }) { Text(stringResource(R.string.android_close)) }
            }
        )
    }

    if (newProfTarget != null) {
        val t = newProfTarget!!
        AlertDialog(
            onDismissRequest = { newProfTarget = null },
            title = { Text(stringResource(R.string.android_new_system_profile, t.system.uppercase())) },
            text = {
                OutlinedTextField(newProfName, { newProfName = it }, label = { Text(stringResource(R.string.android_profile_name)) }, singleLine = true)
            },
            confirmButton = {
                Button(enabled = newProfName.isNotBlank(), onClick = {
                    val slug = newProfName.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_")
                    onAssignLimbo(t, slug, newProfName.trim())
                    newProfName = ""
                    newProfTarget = null
                }) { Text(stringResource(R.string.android_create)) }
            },
            dismissButton = { TextButton(onClick = { newProfTarget = null }) { Text(stringResource(R.string.android_cancel)) } }
        )
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
        // 1. Cloud & Provider (configurazione del provider attivo)
        item { SectionHeader(stringResource(R.string.android_cloud_and_provider)) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "${activeProvider.uppercase()} • " + if (isAuthenticated) stringResource(R.string.android_connected_with_format, formatKind) else stringResource(R.string.android_status_disconnected),
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onConfigureProvider) {
                            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.android_configure))
                        }
                        if (formatKind == "v3" || formatKind == "migration_in_progress") {
                            OutlinedButton(onClick = onMigrateV3) {
                                Text(if (formatKind == "migration_in_progress") stringResource(R.string.android_resume_v4_btn) else stringResource(R.string.android_migrate_v3_to_v4))
                            }
                        }
                    }
                }
            }
        }

        // 2. Trasferimento (cambio provider cloud e importazione v3)
        item { SectionHeader(stringResource(R.string.android_transfer_section)) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.android_switch_cloud_provider), fontWeight = FontWeight.SemiBold)
                    Text(
                        stringResource(R.string.android_switch_cloud_provider_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = onTransferProvider,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Default.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.android_change), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        if (isAuthenticated) {
                            OutlinedButton(
                                onClick = onImportMissingV3,
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.android_rescan), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }

        // 3. Rete & Policy
        item { SectionHeader(stringResource(R.string.android_network_and_policy)) }
        item {
            var wifiOnlyState by remember(wifiOnlyLargeFiles) { mutableStateOf(wifiOnlyLargeFiles) }
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.android_large_files_wifi_only), fontWeight = FontWeight.SemiBold)
                        Text(
                            stringResource(R.string.android_large_files_wifi_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = wifiOnlyState,
                        onCheckedChange = {
                            wifiOnlyState = it
                            onToggleWifiOnly(it)
                        }
                    )
                }
            }
        }

        // 4. Permessi di Sistema
        item { SectionHeader(stringResource(R.string.android_system_permissions)) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.android_battery_exemption), fontWeight = FontWeight.SemiBold)
                            Text(
                                if (batteryOk) stringResource(R.string.android_battery_exemption_on) else stringResource(R.string.android_battery_exemption_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!batteryOk) Button(onClick = onRequestBattery) { Text(stringResource(R.string.android_allow)) }
                        else Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF22C55E))
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.android_notifications), fontWeight = FontWeight.SemiBold)
                            Text(
                                if (notifGranted) stringResource(R.string.android_notifications_on) else stringResource(R.string.android_notifications_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!notifGranted) Button(onClick = onRequestNotif) { Text(stringResource(R.string.android_allow)) }
                        else Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF22C55E))
                    }
                }
            }
        }

        // 3. Profili & Limbo
        item { SectionHeader(stringResource(R.string.android_profiles_and_emulators)) }
        if (limboProfiles.isNotEmpty()) {
            items(limboProfiles, key = { "${it.system}/${it.localProfileId}" }) { limbo ->
                var assigning by remember(limbo.system, limbo.localProfileId) { mutableStateOf(false) }
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF2D2310)), shape = RoundedCornerShape(16.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.android_limbo_header, limbo.system.uppercase(), limbo.localProfileId.take(12)), fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.android_limbo_games, limbo.gameIds.joinToString(", ")), style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button(
                                enabled = !assigning,
                                onClick = {
                                    assigning = true
                                    onAssignLimbo(limbo, "main", "Main")
                                }
                            ) {
                                if (assigning) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.android_linking))
                                } else {
                                    Text(stringResource(R.string.android_link_to_main))
                                }
                            }
                            OutlinedButton(
                                enabled = !assigning,
                                onClick = { newProfTarget = limbo }
                            ) { Text(stringResource(R.string.android_new_profile_dots)) }
                        }
                    }
                }
            }
        }
        if (cloudProfiles.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(stringResource(R.string.android_no_mapped_profiles_yet), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            val profilesBySystem = cloudProfiles.groupBy { it.system.lowercase() }.toSortedMap()
            items(profilesBySystem.entries.toList(), key = { "prof_sys_${it.key}" }) { (sys, profs) ->
                val cardCtx = LocalContext.current
                var iconBmp by remember(sys) { mutableStateOf(SystemIconStore.getCachedIcon(cardCtx, sys)) }
                LaunchedEffect(sys) {
                    if (iconBmp == null) iconBmp = SystemIconStore.fetchIconIfMissing(cardCtx, sys)
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().clickable { selectedSystemForProfiles = sys }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            if (iconBmp != null) {
                                Image(
                                    bitmap = iconBmp!!.asImageBitmap(),
                                    contentDescription = SystemIconStore.displayName(sys),
                                    modifier = Modifier.size(28.dp)
                                )
                            } else {
                                Icon(
                                    Icons.Default.SportsEsports,
                                    contentDescription = SystemIconStore.displayName(sys),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(SystemIconStore.displayName(sys), fontWeight = FontWeight.SemiBold)
                            val countLabel = if (profs.size == 1) stringResource(R.string.android_one_profile) else stringResource(R.string.android_nprofiles, profs.size.toString())
                            Text(
                                stringResource(R.string.android_tap_to_manage_profiles, countLabel),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // 4. Sicurezza & App approvate
        item { SectionHeader(stringResource(R.string.android_security_and_approved_apps)) }
        items(pendingApps, key = { it.packageName }) { req ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.android_request_label, req.appLabel, req.packageName), fontWeight = FontWeight.Bold)
                    Text("Cert SHA-256: ${req.certSha256.take(20)}…", style = MaterialTheme.typography.labelSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onApproveApp(req) }) { Text(stringResource(R.string.android_approve)) }
                        OutlinedButton(onClick = { onRejectApp(req) }) { Text(stringResource(R.string.android_reject)) }
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.android_approved_apps_count, approvedApps.size.toString()), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    if (approvedApps.isEmpty()) {
                        Text(
                            stringResource(R.string.android_no_approved_apps),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        approvedApps.forEach { app ->
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.appLabel, fontWeight = FontWeight.SemiBold)
                                    Text("${app.packageName} • ${app.certSha256.take(12)}…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { onBlockApprovedApp(app) }) { Text(stringResource(R.string.android_block), color = Color(0xFFEF4444)) }
                                TextButton(onClick = { onRevokeApp(app) }) { Text(stringResource(R.string.android_revoke)) }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Text(stringResource(R.string.android_blocked_apps_count, blockedApps.size.toString()), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    if (blockedApps.isEmpty()) {
                        Text(
                            stringResource(R.string.android_no_blocked_apps),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        blockedApps.forEach { app ->
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.appLabel, fontWeight = FontWeight.SemiBold)
                                    Text("${app.packageName} • ${app.certSha256.take(12)}…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { onUnblockApp(app) }) { Text(stringResource(R.string.android_unblock)) }
                                TextButton(onClick = { onApproveBlockedApp(app) }) { Text(stringResource(R.string.android_approve), color = Color(0xFF22C55E)) }
                            }
                        }
                    }
                }
            }
        }

        // 5. About / Version & Update Check
        item { SectionHeader(stringResource(R.string.android_about_section)) }
        item {
            val aboutCtx = LocalContext.current
            val aboutScope = rememberCoroutineScope()
            var checkingUpdate by remember { mutableStateOf(false) }
            var updateStatus by remember { mutableStateOf("") }
            var updateAvailableVersion by remember { mutableStateOf<String?>(null) }
            var updateDownloadUrl by remember { mutableStateOf<String?>(null) }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "CloudRedirect v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        stringResource(R.string.android_build_code, BuildConfig.VERSION_CODE.toString()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (updateAvailableVersion != null) {
                        Text(
                            stringResource(R.string.android_update_available, updateAvailableVersion!!),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF34D399)
                        )
                    } else if (updateStatus.isNotBlank()) {
                        Text(
                            updateStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !checkingUpdate,
                            onClick = {
                                aboutScope.launch {
                                    checkingUpdate = true
                                    updateStatus = ""
                                    updateAvailableVersion = null
                                    updateDownloadUrl = null
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val httpClient = OkHttpClient.Builder()
                                                .connectTimeout(15, TimeUnit.SECONDS)
                                                .readTimeout(15, TimeUnit.SECONDS)
                                                .build()
                                            val req = Request.Builder()
                                                .url("https://api.github.com/repos/Vigno04/CloudRedirect/releases/latest")
                                                .header("User-Agent", "CloudRedirect-Android")
                                                .header("Accept", "application/vnd.github+json")
                                                .build()
                                            httpClient.newCall(req).execute().use { resp ->
                                                if (!resp.isSuccessful) {
                                                    error("HTTP ${resp.code}")
                                                }
                                                val body = resp.body?.string().orEmpty()
                                                val json = org.json.JSONObject(body)
                                                val tag = json.optString("tag_name").trim()
                                                val htmlUrl = json.optString("html_url").trim()
                                                var apkUrl: String? = null
                                                val assets = json.optJSONArray("assets")
                                                if (assets != null) {
                                                    for (i in 0 until assets.length()) {
                                                        val asset = assets.optJSONObject(i) ?: continue
                                                        val name = asset.optString("name")
                                                        if (name.endsWith(".apk", ignoreCase = true)) {
                                                            apkUrl = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                                                            if (apkUrl != null) break
                                                        }
                                                    }
                                                }
                                                Triple(tag, apkUrl ?: htmlUrl, htmlUrl)
                                            }
                                        }
                                    }
                                    result.fold(
                                        onSuccess = { (tag, dlUrl, _) ->
                                            if (tag.isNotBlank() && compareSemVer(tag, BuildConfig.VERSION_NAME) > 0) {
                                                updateAvailableVersion = tag.removePrefix("v").removePrefix("V")
                                                updateDownloadUrl = dlUrl.ifBlank { "https://github.com/Vigno04/CloudRedirect/releases/latest" }
                                            } else {
                                                updateStatus = aboutCtx.getString(R.string.android_up_to_date)
                                            }
                                        },
                                        onFailure = { err ->
                                            updateStatus = aboutCtx.getString(R.string.android_update_check_failed, err.message ?: "unknown")
                                        }
                                    )
                                    checkingUpdate = false
                                }
                            }
                        ) {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (checkingUpdate) stringResource(R.string.android_checking_updates)
                                else stringResource(R.string.android_check_for_updates)
                            )
                        }
                        if (updateAvailableVersion != null && !updateDownloadUrl.isNullOrBlank()) {
                            Button(
                                onClick = {
                                    runCatching {
                                        aboutCtx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(updateDownloadUrl)))
                                    }
                                }
                            ) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.android_download_update))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun ProviderSetupDialog(
    currentProvider: String,
    isAuthenticated: Boolean = false,
    initialMode: String = "menu",
    lockedToSingleProvider: Boolean = false,
    initialGDriveClientId: String,
    initialGDriveClientSecret: String,
    initialR2: OAuthProviderService.R2Credentials = OAuthProviderService.R2Credentials(),
    initialS3: OAuthProviderService.S3Credentials = OAuthProviderService.S3Credentials(),
    initialWebDav: OAuthProviderService.WebDavCredentials = OAuthProviderService.WebDavCredentials(),
    onDismiss: () -> Unit,
    onSelectGDrive: (String, String) -> Unit,
    onSelectOAuth: (String) -> Unit,
    onSaveR2: (String, String, String, String, String) -> Unit,
    onSaveS3: (String, String, String, String, String, String) -> Unit,
    onSaveWebDav: (String, String, String) -> Unit
) {
    var mode by remember(initialMode) { mutableStateOf(initialMode) }
    var gdClientId by remember { mutableStateOf(initialGDriveClientId) }
    var gdClientSecret by remember { mutableStateOf(initialGDriveClientSecret) }
    var r2Account by remember { mutableStateOf(initialR2.accountId) }
    var r2Key by remember { mutableStateOf(initialR2.accessKeyId) }
    var r2Secret by remember { mutableStateOf(initialR2.secretAccessKey) }
    var r2Bucket by remember { mutableStateOf(initialR2.bucket) }
    var r2Endpoint by remember { mutableStateOf(initialR2.customEndpoint) }
    var s3Endpoint by remember { mutableStateOf(initialS3.endpoint) }
    var s3Region by remember { mutableStateOf(initialS3.region.ifBlank { "us-east-1" }) }
    var s3Bucket by remember { mutableStateOf(initialS3.bucket) }
    var s3Key by remember { mutableStateOf(initialS3.accessKeyId) }
    var s3Secret by remember { mutableStateOf(initialS3.secretAccessKey) }
    var s3Prefix by remember { mutableStateOf(initialS3.keyPrefix) }
    var wdUrl by remember { mutableStateOf(initialWebDav.url) }
    var wdUser by remember { mutableStateOf(initialWebDav.username) }
    var wdPass by remember { mutableStateOf(initialWebDav.password) }

    val dialogTitle = when (mode) {
        "gdrive" -> stringResource(R.string.android_settings_gdrive)
        "onedrive" -> stringResource(R.string.android_settings_one_drive)
        "r2" -> stringResource(R.string.android_settings_r2)
        "s3" -> stringResource(R.string.android_settings_s3)
        "webdav" -> stringResource(R.string.android_settings_web_dav)
        else -> stringResource(R.string.android_transfer_change_provider)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(dialogTitle) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (mode) {
                    "menu" -> {
                        Text(stringResource(R.string.android_active_provider, currentProvider.uppercase()), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { mode = "gdrive" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_gdrive)) }
                        Button(onClick = { onSelectOAuth("onedrive") }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_one_drive)) }
                        OutlinedButton(onClick = { mode = "r2" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_r2)) }
                        OutlinedButton(onClick = { mode = "s3" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_s3)) }
                        OutlinedButton(onClick = { mode = "webdav" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_web_dav)) }
                    }
                    "gdrive" -> {
                        val dialogCtx = LocalContext.current
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    stringResource(R.string.android_gdrive_clasp_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    stringResource(R.string.android_gdrive_create_client_id_title),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    stringResource(R.string.android_gdrive_step1) +
                                        stringResource(R.string.android_gdrive_step2) +
                                        stringResource(R.string.android_gdrive_step3) +
                                        stringResource(R.string.android_gdrive_step4) +
                                        stringResource(R.string.android_gdrive_step5),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(4.dp))
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            val uri = Uri.parse("https://console.cloud.google.com/apis/credentials")
                                            dialogCtx.startActivity(Intent(Intent.ACTION_VIEW, uri))
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.android_open_google_cloud_console))
                                }
                            }
                        }
                        OutlinedTextField(gdClientId, { gdClientId = it }, label = { Text(stringResource(R.string.android_custom_client_id_opt)) }, singleLine = true)
                        OutlinedTextField(
                            gdClientSecret,
                            { gdClientSecret = it },
                            label = { Text(stringResource(R.string.android_custom_client_secret_opt)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                    }
                    "onedrive" -> {
                        Text(
                            stringResource(R.string.android_one_drive_reauth_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    "r2" -> {
                        OutlinedTextField(r2Account, { r2Account = it }, label = { Text(stringResource(R.string.android_r2_account_id)) }, singleLine = true)
                        OutlinedTextField(r2Key, { r2Key = it }, label = { Text(stringResource(R.string.android_access_key_id)) }, singleLine = true)
                        OutlinedTextField(
                            r2Secret,
                            { r2Secret = it },
                            label = { Text(stringResource(R.string.android_secret_access_key)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                        OutlinedTextField(r2Bucket, { r2Bucket = it }, label = { Text(stringResource(R.string.android_bucket)) }, singleLine = true)
                        OutlinedTextField(r2Endpoint, { r2Endpoint = it }, label = { Text(stringResource(R.string.android_custom_endpoint_opt)) }, singleLine = true)
                    }
                    "s3" -> {
                        OutlinedTextField(s3Endpoint, { s3Endpoint = it }, label = { Text(stringResource(R.string.android_s3_endpoint_hint)) }, singleLine = true)
                        OutlinedTextField(s3Region, { s3Region = it }, label = { Text(stringResource(R.string.android_s3_region_hint)) }, singleLine = true)
                        OutlinedTextField(s3Bucket, { s3Bucket = it }, label = { Text(stringResource(R.string.android_bucket)) }, singleLine = true)
                        OutlinedTextField(s3Key, { s3Key = it }, label = { Text(stringResource(R.string.android_access_key_id)) }, singleLine = true)
                        OutlinedTextField(
                            s3Secret,
                            { s3Secret = it },
                            label = { Text(stringResource(R.string.android_secret_access_key)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                        OutlinedTextField(s3Prefix, { s3Prefix = it }, label = { Text(stringResource(R.string.android_key_prefix_opt)) }, singleLine = true)
                    }
                    "webdav" -> {
                        OutlinedTextField(wdUrl, { wdUrl = it }, label = { Text(stringResource(R.string.android_web_dav_url)) }, singleLine = true)
                        OutlinedTextField(wdUser, { wdUser = it }, label = { Text(stringResource(R.string.android_username)) }, singleLine = true)
                        OutlinedTextField(
                            wdPass,
                            { wdPass = it },
                            label = { Text(stringResource(R.string.android_password)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (mode) {
                "gdrive" -> {
                    val alreadyAuthedSameKey = isAuthenticated &&
                        currentProvider == "gdrive" &&
                        gdClientId.trim() == initialGDriveClientId.trim() &&
                        gdClientSecret.trim() == initialGDriveClientSecret.trim()
                    if (alreadyAuthedSameKey) {
                        OutlinedButton(
                            onClick = { onSelectGDrive(gdClientId, gdClientSecret) }
                        ) { Text(stringResource(R.string.android_switch_account)) }
                    } else {
                        Button(
                            onClick = { onSelectGDrive(gdClientId, gdClientSecret) }
                        ) { Text(stringResource(R.string.android_sign_in_google)) }
                    }
                }
                "onedrive" -> Button(
                    onClick = { onSelectOAuth("onedrive") }
                ) { Text(stringResource(R.string.android_sign_in_one_drive)) }
                "r2" -> Button(
                    enabled = r2Key.isNotBlank() && r2Secret.isNotBlank() && r2Bucket.isNotBlank(),
                    onClick = { onSaveR2(r2Account, r2Key, r2Secret, r2Bucket, r2Endpoint) }
                ) { Text(stringResource(R.string.android_save_r2)) }
                "s3" -> Button(
                    enabled = s3Key.isNotBlank() && s3Secret.isNotBlank() && s3Bucket.isNotBlank(),
                    onClick = { onSaveS3(s3Endpoint, s3Region, s3Bucket, s3Key, s3Secret, s3Prefix) }
                ) { Text(stringResource(R.string.android_save_s3)) }
                "webdav" -> Button(
                    enabled = wdUrl.isNotBlank(),
                    onClick = { onSaveWebDav(wdUrl, wdUser, wdPass) }
                ) { Text(stringResource(R.string.android_save_web_dav)) }
                else -> TextButton(onClick = onDismiss) { Text(stringResource(R.string.android_close)) }
            }
        },
        dismissButton = {
            if (mode != "menu") {
                if (lockedToSingleProvider) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.android_cancel)) }
                } else {
                    TextButton(onClick = { mode = "menu" }) { Text(stringResource(R.string.android_back)) }
                }
            }
        }
    )
}
