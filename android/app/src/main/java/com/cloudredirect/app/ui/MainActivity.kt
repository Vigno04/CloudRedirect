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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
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

private enum class MainTab(val label: String) {
    Games("Giochi"),
    Stats("Statistiche"),
    Settings("Impostazioni")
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

private fun formatTs(ts: Long): String {
    if (ts <= 0L) return "Mai"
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
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var limboProfiles by remember { mutableStateOf<List<PendingLimboProfile>>(emptyList()) }
    var cloudProfiles by remember { mutableStateOf<List<CloudProfileRow>>(emptyList()) }
    var activityRows by remember { mutableStateOf<List<ActivityRow>>(emptyList()) }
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

            // 2. Auth check
            val authRes = client.authStatus(activeProvider)
            val authed = authRes.optBoolean("authenticated", false)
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
                                title = "Steam App $appId",
                                cn = 0L,
                                updatedAt = 0L,
                                deviceName = "Cloud v3",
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
                            if (sys == "steam") "Steam App $gid"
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

    // Mandatory startup popup for Notifications & Battery Optimization
    if ((!notifGranted || !batteryOk) && !permissionStepDismissed) {
        AlertDialog(
            onDismissRequest = { /* Require explicit choice */ },
            icon = { Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text("Permessi necessari") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Per funzionare correttamente in background con GameNative ed Eden, CloudRedirect ha bisogno di questi permessi:",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            if (notifGranted) Icons.Default.CheckCircle else Icons.Default.NotificationsActive,
                            contentDescription = null,
                            tint = if (notifGranted) Color(0xFF22C55E) else Color(0xFFF59E0B)
                        )
                        Text("Notifiche (approvazione app e profili Switch)", style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            if (batteryOk) Icons.Default.CheckCircle else Icons.Default.BatteryChargingFull,
                            contentDescription = null,
                            tint = if (batteryOk) Color(0xFF22C55E) else Color(0xFFF59E0B)
                        )
                        Text("Esclusione risparmio energetico (evita blocchi di rete/OAuth)", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                if (!notifGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Button(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                        Text("Attiva Notifiche")
                    }
                } else if (!batteryOk) {
                    Button(onClick = {
                        requestIgnoreBatteryOptimizations(ctx)
                        batteryOk = isIgnoringBatteryOptimizations(ctx)
                    }) {
                        Text("Disattiva Risparmio")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    notifGranted = hasNotificationPermission(ctx)
                    batteryOk = isIgnoringBatteryOptimizations(ctx)
                    if (notifGranted && batteryOk) permissionStepDismissed = true
                    else setStatus("Devi concedere Notifiche ed Esclusione batteria per usare il sync in background.", error = true)
                }) { Text("Verifica") }
            }
        )
    }

    // Effective v3 -> v4 migration popup
    if (showV3Dialog && notifGranted && batteryOk) {
        val isResume = formatKind == "migration_in_progress"
        AlertDialog(
            onDismissRequest = { /* Encourage completing migration */ },
            icon = { Icon(Icons.Default.CloudSync, contentDescription = null, tint = Color(0xFFF59E0B)) },
            title = { Text(if (isResume) "Riprendi passaggio a v4" else "Formato salvataggi v3 rilevato") },
            text = {
                Text(
                    if (isResume) {
                        "È presente una migrazione v3 → v4 interrotta (probabilmente per rate-limit di Google Drive). Vuoi riprendere da dove eri rimasto?"
                    } else {
                        "I tuoi salvataggi sul cloud sono nel vecchio formato v3. Vuoi passare a v4 per abilitare il supporto multi-sistema (Steam, Switch/Eden) e lo storico stile Git?\n\nI vecchi file v3 resteranno intatti come backup."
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
                }) { Text(if (isResume) "Riprendi v4" else "Passa a v4") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showV3Dialog = false
                    setStatus("Modalità v4 richiesta per abilitare Switch/Eden e lo storico Git. Trascina dall'alto o vai in Impostazioni per migrare.", error = true)
                }) { Text("Non ora") }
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
            title = { Text("Stato Connessione Cloud") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Provider: ${activeProvider.uppercase()}", fontWeight = FontWeight.SemiBold)
                    Text("Stato: " + if (isAuthenticated) "Connesso" else "Non connesso")
                    Text("Formato salvataggi: ${formatKind.uppercase()}")
                    Text("Dispositivo: ${client.deviceName}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "Per cambiare o configurare il provider, vai in Impostazioni → Cloud & Provider.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showConnectionStatusDialog = false }) { Text("Chiudi") }
            }
        )
    }

    if (showProviderDialog) {
        ProviderSetupDialog(
            currentProvider = activeProvider,
            initialMode = providerDialogInitialMode,
            lockedToSingleProvider = providerDialogLocked,
            initialGDriveClientId = oauth.getCustomGDriveClientId(),
            initialGDriveClientSecret = oauth.getCustomGDriveClientSecret(),
            onDismiss = { showProviderDialog = false },
            onSelectGDrive = { customCid, customSecret ->
                showProviderDialog = false
                oauth.saveCustomGDriveOAuth(customCid, customSecret)
                client.setActiveProvider("gdrive")
                activeProvider = "gdrive"
                scope.launch {
                    isBusy = true
                    setStatus("Apertura browser per accesso Google Drive…")
                    val r = oauth.authorizeOAuth("gdrive")
                    r.fold(
                        onSuccess = { setStatus(it, error = false) },
                        onFailure = { setStatus("Errore login: ${it.message}", error = true) }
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
                    setStatus("Apertura browser per accesso ${prov.uppercase()}…")
                    val r = oauth.authorizeOAuth(prov)
                    r.fold(
                        onSuccess = { setStatus(it, error = false) },
                        onFailure = { setStatus("Errore login: ${it.message}", error = true) }
                    )
                    refreshAll()
                }
            },
            onSaveR2 = { acct, key, secret, bucket, endpoint ->
                showProviderDialog = false
                oauth.saveR2Credentials(acct, key, secret, bucket, endpoint)
                client.setActiveProvider("r2")
                activeProvider = "r2"
                setStatus("Credenziali Cloudflare R2 salvate")
                refreshAll()
            },
            onSaveS3 = { endpoint, region, bucket, key, secret, prefix ->
                showProviderDialog = false
                oauth.saveS3Credentials(endpoint, region, bucket, key, secret, prefix)
                client.setActiveProvider("s3")
                activeProvider = "s3"
                setStatus("Credenziali S3 salvate")
                refreshAll()
            },
            onSaveWebDav = { url, user, pass ->
                showProviderDialog = false
                oauth.saveWebDavCredentials(url, user, pass)
                client.setActiveProvider("webdav")
                activeProvider = "webdav"
                setStatus("Credenziali WebDAV salvate")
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
                            else "Non connesso",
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
                            contentDescription = "Stato Cloud",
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
                                    contentDescription = tab.label
                                )
                            }
                        },
                        label = { Text(tab.label) }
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
                                    text = migrationState.message.ifBlank { "Migrazione v3 → v4…" },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                if (migrationState.running) {
                                    Text("${migrationState.percent}%", fontWeight = FontWeight.Bold)
                                } else {
                                    IconButton(onClick = { MigrationRunner.clearResult() }, modifier = Modifier.size(24.dp)) {
                                        Icon(Icons.Default.Close, contentDescription = "Chiudi", modifier = Modifier.size(16.dp))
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
                                        Text(if (migrationState.pausing) "Pausa…" else "Pausa")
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
                                        Text("Riprendi v4")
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
                                    text = if (formatKind == "migration_in_progress") "Trasferimento v3 → v4 in sospeso"
                                    else "Cloud in formato v3",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Copia sicura dei salvataggi in v4 (i file v3 restano intatti).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Button(onClick = {
                                val acct = v3Accounts.firstOrNull() ?: ""
                                MigrationRunner.startMigration(ctx, activeProvider, acct) { refreshAll() }
                            }) {
                                Text(if (formatKind == "migration_in_progress") "Riprendi v4" else "Migra a v4")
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
                                Icon(Icons.Default.Close, contentDescription = "Chiudi", modifier = Modifier.size(16.dp))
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
                                    if (r.optBoolean("success")) "Cloud v4 inizializzato!" else "Errore: ${r.optString("error")}",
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
                                    if (res.optBoolean("success")) "Profilo collegato! Giochi caricati: ${res.optInt("flushed_games")}"
                                    else "Errore: ${res.optString("error")}",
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
                                    if (res.optBoolean("success")) "Profilo rinominato in \"$newName\""
                                    else "Errore rinomina: ${res.optString("error")}",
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
                        Text("Permessi consigliati per sync affidabile", fontWeight = FontWeight.Bold)
                        Text(
                            "Consenti notifiche ed escludi CloudRedirect dal risparmio energetico così Android non blocca il sync o il login.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!batteryOk) {
                                Button(onClick = onRequestBattery) { Text("Escludi batteria") }
                            }
                            if (!notifGranted) {
                                OutlinedButton(onClick = onRequestNotif) { Text("Notifiche") }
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
                            Text("Azioni richieste", fontWeight = FontWeight.Bold)
                            val parts = buildList {
                                if (pendingAppsCount > 0) add("$pendingAppsCount app in attesa di approvazione")
                                if (limboCount > 0) add("$limboCount profili emulatore nel Limbo")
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
                        Text("Formato salvataggi v3 rilevato", fontWeight = FontWeight.Bold, color = Color(0xFFFBBF24))
                        Text(
                            "Passa a v4 per supporto multi-sistema (Steam + Switch/Eden), storico stile Git e sync più veloce. I vecchi file v3 restano intatti.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onMigrateV3) { Text("Passa a v4") }
                            TextButton(onClick = onDismissV3Banner) { Text("Più tardi") }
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
                        Text("Benvenuto in CloudRedirect v4", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Collega Google Drive, OneDrive, Cloudflare R2 o WebDAV per sincronizzare i tuoi salvataggi Steam e Switch (Eden) con storico stile Git.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = onOpenProvider) { Text("Collega Provider Cloud") }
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
                        Text("Cloud pronto per v4", fontWeight = FontWeight.Bold)
                        Button(onClick = onInitV4) { Text("Inizializza struttura v4") }
                    }
                }
            }
        } else {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Cerca gioco o ID…") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                val systemChips = remember(games) {
                    val base = linkedMapOf("all" to "Tutti")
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
                    items(systemChips) { (id, label) ->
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
                            Text("Nessun gioco sincronizzato ancora", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Avvia un gioco da GameNative o Eden (dopo averli approvati in Impostazioni → Sicurezza) per vederlo apparire qui.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(filteredGames) { game ->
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
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            if (game.system == "switch") Color(0xFF451A1A) else Color(0xFF102A43)
                                        )
                                ) {
                                    Text(
                                        text = if (game.system == "switch") "SW" else "ST",
                                        fontWeight = FontWeight.Bold,
                                        color = if (game.system == "switch") Color(0xFFFCA5A5) else Color(0xFF7DD3FC)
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
                                        if (game.isV3) append("Formato v3")
                                        else {
                                            append("CN #${game.cn} • ${game.fileCount} file")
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
                "Pull completato (CN #${r.optLong("cloud_cn")}, ${r.optInt("downloaded_blobs")} scaricati, ${r.optInt("skipped_unchanged")} invariati)"
            } else {
                "Errore pull: ${r.optString("error")}"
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
                note = if (force) "Push manuale (conflitto risolto: Locale)" else "Push manuale da Android",
                force = force,
                provider = activeProvider
            )
            if (r.optBoolean("success")) {
                conflictReason = null
                msg = "Push completato: nuovo CN #${r.optLong("new_cn")}"
                loadTimeline()
            } else if (r.optBoolean("guardrail_triggered", false)) {
                conflictReason = r.optString("error", "Differenza rilevata tra salvataggio locale e cloud")
            } else {
                msg = "Errore push: ${r.optString("error")}"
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
                    msg = "Errore export: ${pullR.optString("error")}"
                    busy = false
                    return@launch
                }
                val ok = runCatching {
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
                msg = if (ok) "Export ZIP completato!" else "Errore durante la creazione dello ZIP"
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
                val extracted = runCatching {
                    localManualDir.deleteRecursively()
                    localManualDir.mkdirs()
                    var count = 0
                    ctx.contentResolver.openInputStream(uri)?.use { ins ->
                        ZipInputStream(ins).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                if (!entry.isDirectory && !entry.name.contains("..")) {
                                    val outFile = File(localManualDir, entry.name)
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { zis.copyTo(it) }
                                    count++
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    }
                    count
                }.getOrDefault(0)
                if (extracted > 0) {
                    performPush(force = false)
                } else {
                    msg = "Archivio ZIP vuoto o non valido"
                    busy = false
                }
            }
        }
    }

    if (conflictReason != null) {
        AlertDialog(
            onDismissRequest = { conflictReason = null },
            title = { Text("Conflitto Locale vs Cloud") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Il guardrail anti-corruzione ha rilevato una differenza importante prima del caricamento:",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        conflictReason.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFF59E0B)
                    )
                    Text(
                        "Quale versione vuoi mantenere?",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(onClick = { performPush(force = true) }) { Text("Usa Locale") }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    conflictReason = null
                    performPull()
                }) { Text("Usa Cloud") }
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
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Indietro")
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
                Tab(selected = subTab == 0, onClick = { subTab = 0 }, text = { Text("Salvataggi") })
                Tab(selected = subTab == 1, onClick = { subTab = 1 }, text = { Text("Achievement") })
                Tab(selected = subTab == 2, onClick = { subTab = 2 }, text = { Text("Playtime") })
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
                                ) { Text("Pull", maxLines = 1, softWrap = false) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { performPush(force = false) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                ) { Text("Push", maxLines = 1, softWrap = false) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { exportZipLauncher.launch("${game.system}_${game.gameId}_saves.zip") },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                ) { Text("Export", maxLines = 1, softWrap = false) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { importZipLauncher.launch(arrayOf("application/zip")) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                ) { Text("Import", maxLines = 1, softWrap = false) }
                            }
                        }
                    }
                    if (game.isV3) {
                        item {
                            Text("Migra a v4 per visualizzare e ripristinare gli snapshot stile Git di questo gioco.")
                        }
                    } else if (snapshots.isEmpty()) {
                        item { Text("Nessuno snapshot disponibile.") }
                    } else {
                        items(snapshots) { snap ->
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
                                        Text(formatTs(snap.ts), style = MaterialTheme.typography.labelSmall)
                                    }
                                    Text(
                                        "${snap.deviceName} (${snap.platform}) • ${snap.fileCount} file • ${snap.totalBytes / 1024} KB",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (snap.note.isNotBlank()) Text(snap.note, style = MaterialTheme.typography.labelSmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                                        OutlinedButton(onClick = {
                                            scope.launch {
                                                busy = true
                                                client.pinSnapshot(game.system, game.profile, game.gameId, snap.cn, !snap.pinned, activeProvider)
                                                loadTimeline()
                                            }
                                        }) { Text(if (snap.pinned) "Rimuovi Pin" else "Pinna") }
                                        Button(onClick = {
                                            scope.launch {
                                                busy = true
                                                val tmpDir = File(ctx.cacheDir, "rb_${game.gameId}").apply { mkdirs() }
                                                val r = client.rollbackGame(game.system, game.profile, game.gameId, snap.cn, tmpDir, activeProvider)
                                                msg = if (r.optBoolean("success")) "Ripristinato CN #${snap.cn} → nuovo CN #${r.optLong("new_cn")}"
                                                else "Errore rollback: ${r.optString("error")}"
                                                loadTimeline()
                                            }
                                        }) { Text("Ripristina") }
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
                                "Nessun achievement registrato per questo gioco su StatsStore. Se hai giocato su PC, usa «Riscansiona» in Impostazioni → Trasferimento per importarli da v3.",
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
                                        Text("Achievement sbloccati", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text("${achs.size}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color(0xFF34D399))
                                    }
                                }
                            }
                            items(achs) { ach ->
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
                                                if (ach.unlockTime > 0L) "Sbloccato il ${formatTs(ach.unlockTime)}" else "Sbloccato",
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
                                Text("Tempo totale di gioco", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("${totalMins / 60}h ${totalMins % 60}m", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Text(
                                    "PC: ${pcMins / 60}h ${pcMins % 60}m • Android: ${androidMins / 60}h ${androidMins % 60}m",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if ((appStats?.minutesTwoWeeks ?: 0L) > 0L) {
                                    val w2 = appStats!!.minutesTwoWeeks
                                    Text(
                                        "Ultime 2 settimane: ${w2 / 60}h ${w2 % 60}m",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                if ((appStats?.lastPlayed ?: 0L) > 0L) {
                                    Text(
                                        "Ultima partita: ${formatTs(appStats!!.lastPlayed)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    val devices = appStats?.perDevice.orEmpty().entries.sortedByDescending { it.value }
                    if (devices.isNotEmpty()) {
                        items(devices) { (dev, mins) ->
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
                                Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(dev, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                    Text("${mins / 60}h ${mins % 60}m", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    items(sessions.reversed()) { s ->
                        val d = ((s.endTs - s.startTs) / 60L).coerceAtLeast(1L)
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
                            Row(modifier = Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${formatTs(s.startTs)} • ${s.platform}", style = MaterialTheme.typography.bodySmall)
                                Text("${d} min", fontWeight = FontWeight.Bold)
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
                KpiCard("Ore totali", "${totalMinutes / 60}h ${totalMinutes % 60}m", Modifier.weight(1f))
                KpiCard("Giochi", gameCount.toString(), Modifier.weight(1f))
                KpiCard("Achievement", totalAchievements.toString(), Modifier.weight(1f))
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Attività ultime 12 settimane", fontWeight = FontWeight.Bold)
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
                        "PC: ${pcMinutes / 60}h ${pcMinutes % 60}m • Android: ${androidMinutes / 60}h ${androidMinutes % 60}m • Dispositivo: $deviceName",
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
            title = { Text("Rinomina profilo") },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text("Nuovo nome") },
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
                ) { Text("Salva") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Annulla") }
            }
        )
    }

    if (selectedSystemForProfiles != null) {
        val sysKey = selectedSystemForProfiles!!
        val sysProfs = cloudProfiles.filter { it.system.equals(sysKey, ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { selectedSystemForProfiles = null },
            title = { Text("Profili — ${SystemIconStore.displayName(sysKey)}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (sysProfs.isEmpty()) {
                        Text("Nessun profilo mappato.", style = MaterialTheme.typography.bodySmall)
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
                                        Icon(Icons.Default.Edit, contentDescription = "Rinomina profilo")
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedSystemForProfiles = null }) { Text("Chiudi") }
            }
        )
    }

    if (newProfTarget != null) {
        val t = newProfTarget!!
        AlertDialog(
            onDismissRequest = { newProfTarget = null },
            title = { Text("Nuovo profilo ${t.system.uppercase()}") },
            text = {
                OutlinedTextField(newProfName, { newProfName = it }, label = { Text("Nome profilo") }, singleLine = true)
            },
            confirmButton = {
                Button(enabled = newProfName.isNotBlank(), onClick = {
                    val slug = newProfName.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_")
                    onAssignLimbo(t, slug, newProfName.trim())
                    newProfName = ""
                    newProfTarget = null
                }) { Text("Crea") }
            },
            dismissButton = { TextButton(onClick = { newProfTarget = null }) { Text("Annulla") } }
        )
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
        // 1. Cloud & Provider (configurazione del provider attivo)
        item { SectionHeader("Cloud & Provider") }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "${activeProvider.uppercase()} • " + if (isAuthenticated) "Connesso ($formatKind)" else "Non connesso",
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onConfigureProvider) {
                            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Configura")
                        }
                        if (formatKind == "v3" || formatKind == "migration_in_progress") {
                            OutlinedButton(onClick = onMigrateV3) {
                                Text(if (formatKind == "migration_in_progress") "Riprendi v4" else "Migra v3 → v4")
                            }
                        }
                    }
                }
            }
        }

        // 2. Trasferimento (cambio provider cloud e importazione v3)
        item { SectionHeader("Trasferimento") }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Cambia Provider Cloud", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Passa a un altro provider (Google Drive, OneDrive, Cloudflare R2, S3 o WebDAV) oppure importa eventuali giochi v3 mancanti.",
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
                            Text("Cambia", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        if (isAuthenticated) {
                            OutlinedButton(
                                onClick = onImportMissingV3,
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Riscansiona", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }

        // 3. Rete & Policy
        item { SectionHeader("Rete & Policy") }
        item {
            var wifiOnlyState by remember(wifiOnlyLargeFiles) { mutableStateOf(wifiOnlyLargeFiles) }
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("File grandi solo su Wi-Fi", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Rimanda i caricamenti superiori a 10 MB se sei su rete mobile.",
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
        item { SectionHeader("Permessi di Sistema") }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Esclusione risparmio energetico", fontWeight = FontWeight.SemiBold)
                            Text(
                                if (batteryOk) "Attiva — Android non interrompe i sync" else "Consigliata per evitare interruzioni OAuth e sync",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!batteryOk) Button(onClick = onRequestBattery) { Text("Consenti") }
                        else Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF22C55E))
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Notifiche", fontWeight = FontWeight.SemiBold)
                            Text(
                                if (notifGranted) "Attive — ricevi avvisi per nuove app e profili Switch" else "Necessarie per avvisi di sicurezza e Limbo",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!notifGranted) Button(onClick = onRequestNotif) { Text("Consenti") }
                        else Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF22C55E))
                    }
                }
            }
        }

        // 3. Profili & Limbo
        item { SectionHeader("Profili & Emulatori") }
        if (limboProfiles.isNotEmpty()) {
            items(limboProfiles, key = { "${it.system}/${it.localProfileId}" }) { limbo ->
                var assigning by remember(limbo.system, limbo.localProfileId) { mutableStateOf(false) }
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF2D2310)), shape = RoundedCornerShape(16.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Limbo: ${limbo.system.uppercase()} • ${limbo.localProfileId.take(12)}…", fontWeight = FontWeight.Bold)
                        Text("Giochi: ${limbo.gameIds.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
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
                                    Text("Collegamento…")
                                } else {
                                    Text("Collega a Main")
                                }
                            }
                            OutlinedButton(
                                enabled = !assigning,
                                onClick = { newProfTarget = limbo }
                            ) { Text("Nuovo profilo…") }
                        }
                    }
                }
            }
        }
        if (cloudProfiles.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("Nessun profilo mappato ancora.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            val countLabel = if (profs.size == 1) "1 profilo" else "${profs.size} profili"
                            Text(
                                "$countLabel • tocca per gestire e rinominare",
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
        item { SectionHeader("Sicurezza & App Approvate") }
        items(pendingApps) { req ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Richiesta: ${req.appLabel} (${req.packageName})", fontWeight = FontWeight.Bold)
                    Text("Cert SHA-256: ${req.certSha256.take(20)}…", style = MaterialTheme.typography.labelSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onApproveApp(req) }) { Text("Approva") }
                        OutlinedButton(onClick = { onRejectApp(req) }) { Text("Rifiuta") }
                    }
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("App Approvate (${approvedApps.size})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    if (approvedApps.isEmpty()) {
                        Text(
                            "Nessuna app approvata. Tutte le chiamate esterne al bridge com.cloudredirect.bridge vengono bloccate fino alla tua approvazione.",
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
                                TextButton(onClick = { onBlockApprovedApp(app) }) { Text("Blocca", color = Color(0xFFEF4444)) }
                                TextButton(onClick = { onRevokeApp(app) }) { Text("Revoca") }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Text("App Bloccate (${blockedApps.size})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    if (blockedApps.isEmpty()) {
                        Text(
                            "Nessuna app bloccata.",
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
                                TextButton(onClick = { onUnblockApp(app) }) { Text("Sblocca") }
                                TextButton(onClick = { onApproveBlockedApp(app) }) { Text("Approva", color = Color(0xFF22C55E)) }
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
    initialMode: String = "menu",
    lockedToSingleProvider: Boolean = false,
    initialGDriveClientId: String,
    initialGDriveClientSecret: String,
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
    var r2Account by remember { mutableStateOf("") }
    var r2Key by remember { mutableStateOf("") }
    var r2Secret by remember { mutableStateOf("") }
    var r2Bucket by remember { mutableStateOf("") }
    var r2Endpoint by remember { mutableStateOf("") }
    var s3Endpoint by remember { mutableStateOf("") }
    var s3Region by remember { mutableStateOf("us-east-1") }
    var s3Bucket by remember { mutableStateOf("") }
    var s3Key by remember { mutableStateOf("") }
    var s3Secret by remember { mutableStateOf("") }
    var s3Prefix by remember { mutableStateOf("") }
    var wdUrl by remember { mutableStateOf("") }
    var wdUser by remember { mutableStateOf("") }
    var wdPass by remember { mutableStateOf("") }

    val dialogTitle = when (mode) {
        "gdrive" -> "Impostazioni Google Drive"
        "onedrive" -> "Impostazioni OneDrive"
        "r2" -> "Impostazioni Cloudflare R2"
        "s3" -> "Impostazioni S3"
        "webdav" -> "Impostazioni WebDAV"
        else -> "Trasferimento / Cambia Provider"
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
                        Text("Attivo: ${currentProvider.uppercase()}", style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { mode = "gdrive" }, modifier = Modifier.fillMaxWidth()) { Text("Google Drive (OAuth)") }
                        Button(onClick = { onSelectOAuth("onedrive") }, modifier = Modifier.fillMaxWidth()) { Text("OneDrive (OAuth)") }
                        OutlinedButton(onClick = { mode = "r2" }, modifier = Modifier.fillMaxWidth()) { Text("Cloudflare R2 (consigliato)") }
                        OutlinedButton(onClick = { mode = "s3" }, modifier = Modifier.fillMaxWidth()) { Text("S3 Generico (AWS / MinIO / B2)") }
                        OutlinedButton(onClick = { mode = "webdav" }, modifier = Modifier.fillMaxWidth()) { Text("WebDAV") }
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
                                    "Nota: la chiave condivisa predefinita (clasp) è sconsigliata per migrazioni v3 → v4 o trasferimenti pesanti perché soggetta ai limiti HTTP 403 di Google.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Come creare un Client ID gratuito (elimina i limiti 403):",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    "1. Apri Google Cloud Console e crea un progetto\n" +
                                        "2. Abilita «Google Drive API» nella Libreria API\n" +
                                        "3. Schermata consenso OAuth → Esterno → aggiungi la tua email tra gli Utenti di test\n" +
                                        "4. Credenziali → Crea credenziali → ID client OAuth → App desktop\n" +
                                        "5. Incolla Client ID e Client Secret qui sotto",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(4.dp))
                                OutlinedButton(
                                    onClick = {
                                        val uri = Uri.parse("https://console.cloud.google.com/apis/credentials")
                                        dialogCtx.startActivity(Intent(Intent.ACTION_VIEW, uri))
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Apri Google Cloud Console")
                                }
                            }
                        }
                        OutlinedTextField(gdClientId, { gdClientId = it }, label = { Text("Client ID personalizzato (opzionale)") }, singleLine = true)
                        OutlinedTextField(gdClientSecret, { gdClientSecret = it }, label = { Text("Client Secret personalizzato (opzionale)") }, singleLine = true)
                    }
                    "onedrive" -> {
                        Text(
                            "Riautentica il tuo account Microsoft OneDrive tramite OAuth.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    "r2" -> {
                        OutlinedTextField(r2Account, { r2Account = it }, label = { Text("Account ID (32 hex)") }, singleLine = true)
                        OutlinedTextField(r2Key, { r2Key = it }, label = { Text("Access Key ID") }, singleLine = true)
                        OutlinedTextField(r2Secret, { r2Secret = it }, label = { Text("Secret Access Key") }, singleLine = true)
                        OutlinedTextField(r2Bucket, { r2Bucket = it }, label = { Text("Bucket") }, singleLine = true)
                        OutlinedTextField(r2Endpoint, { r2Endpoint = it }, label = { Text("Endpoint custom (opzionale)") }, singleLine = true)
                    }
                    "s3" -> {
                        OutlinedTextField(s3Endpoint, { s3Endpoint = it }, label = { Text("Endpoint (es. https://s3.eu-central-1.amazonaws.com)") }, singleLine = true)
                        OutlinedTextField(s3Region, { s3Region = it }, label = { Text("Region (es. us-east-1)") }, singleLine = true)
                        OutlinedTextField(s3Bucket, { s3Bucket = it }, label = { Text("Bucket") }, singleLine = true)
                        OutlinedTextField(s3Key, { s3Key = it }, label = { Text("Access Key ID") }, singleLine = true)
                        OutlinedTextField(s3Secret, { s3Secret = it }, label = { Text("Secret Access Key") }, singleLine = true)
                        OutlinedTextField(s3Prefix, { s3Prefix = it }, label = { Text("Key Prefix (opzionale)") }, singleLine = true)
                    }
                    "webdav" -> {
                        OutlinedTextField(wdUrl, { wdUrl = it }, label = { Text("URL WebDAV") }, singleLine = true)
                        OutlinedTextField(wdUser, { wdUser = it }, label = { Text("Username") }, singleLine = true)
                        OutlinedTextField(wdPass, { wdPass = it }, label = { Text("Password") }, singleLine = true)
                    }
                }
            }
        },
        confirmButton = {
            when (mode) {
                "gdrive" -> Button(
                    onClick = { onSelectGDrive(gdClientId, gdClientSecret) }
                ) { Text("Accedi con Google") }
                "onedrive" -> Button(
                    onClick = { onSelectOAuth("onedrive") }
                ) { Text("Accedi con OneDrive") }
                "r2" -> Button(
                    enabled = r2Key.isNotBlank() && r2Secret.isNotBlank() && r2Bucket.isNotBlank(),
                    onClick = { onSaveR2(r2Account, r2Key, r2Secret, r2Bucket, r2Endpoint) }
                ) { Text("Salva R2") }
                "s3" -> Button(
                    enabled = s3Key.isNotBlank() && s3Secret.isNotBlank() && s3Bucket.isNotBlank(),
                    onClick = { onSaveS3(s3Endpoint, s3Region, s3Bucket, s3Key, s3Secret, s3Prefix) }
                ) { Text("Salva S3") }
                "webdav" -> Button(
                    enabled = wdUrl.isNotBlank(),
                    onClick = { onSaveWebDav(wdUrl, wdUser, wdPass) }
                ) { Text("Salva WebDAV") }
                else -> TextButton(onClick = onDismiss) { Text("Chiudi") }
            }
        },
        dismissButton = {
            if (mode != "menu") {
                if (lockedToSingleProvider) {
                    TextButton(onClick = onDismiss) { Text("Annulla") }
                } else {
                    TextButton(onClick = { mode = "menu" }) { Text("Indietro") }
                }
            }
        }
    )
}
