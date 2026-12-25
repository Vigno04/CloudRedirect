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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cloudredirect.app.R
import com.cloudredirect.app.core.MigrationRunner
import com.cloudredirect.app.ui.dialogs.ProviderSetupDialog
import com.cloudredirect.app.ui.model.GameSummary
import com.cloudredirect.app.ui.model.MainTab
import com.cloudredirect.app.ui.screens.GameDetailScreen
import com.cloudredirect.app.ui.screens.GamesTab
import com.cloudredirect.app.ui.screens.SettingsTab
import com.cloudredirect.app.ui.screens.StatsTab
import com.cloudredirect.app.ui.theme.CloudRedirectTheme
import com.cloudredirect.app.ui.viewmodel.CloudRedirectViewModel

class MainActivity : ComponentActivity() {
    private val openSettingsNonce = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getStringExtra("open_tab") == "settings") {
            openSettingsNonce.value += 1
        }
        setContent {
            CloudRedirectTheme {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudRedirectApp(
    openSettingsSignal: Int = 0,
    vm: CloudRedirectViewModel = viewModel()
) {
    val ctx = LocalContext.current
    val ui by vm.uiState.collectAsState()
    val migrationState by MigrationRunner.state.collectAsState()

    var activeTab by remember { mutableStateOf(MainTab.Games) }
    var selectedGame by remember { mutableStateOf<GameSummary?>(null) }

    var showProviderDialog by remember { mutableStateOf(false) }
    var providerDialogInitialMode by remember { mutableStateOf("menu") }
    var providerDialogLocked by remember { mutableStateOf(false) }
    var showConnectionStatusDialog by remember { mutableStateOf(false) }

    var notifGranted by remember { mutableStateOf(hasNotificationPermission(ctx)) }
    var batteryOk by remember { mutableStateOf(isIgnoringBatteryOptimizations(ctx)) }
    var permissionStepDismissed by remember { mutableStateOf(false) }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notifGranted = granted
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshLocalSecurityAndLimbo()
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

    LaunchedEffect(openSettingsSignal) {
        if (openSettingsSignal > 0) {
            selectedGame = null
            activeTab = MainTab.Settings
            vm.refreshLocalSecurityAndLimbo()
        }
    }

    LaunchedEffect(activeTab, ui.cloudProfiles, ui.formatKind) {
        if (activeTab == MainTab.Stats) {
            vm.ensureActivityLoaded()
        }
    }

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
                TextButton(onClick = { permissionStepDismissed = true }) {
                    Text(stringResource(R.string.android_later))
                }
            }
        )
    }

    if (showConnectionStatusDialog) {
        AlertDialog(
            onDismissRequest = { showConnectionStatusDialog = false },
            icon = {
                Icon(
                    imageVector = when {
                        !ui.isAuthenticated -> Icons.Default.CloudOff
                        ui.formatKind == "v4" -> Icons.Default.CloudDone
                        else -> Icons.Default.CloudSync
                    },
                    contentDescription = null,
                    tint = when {
                        !ui.isAuthenticated || ui.formatKind == "error" -> Color(0xFFEF4444)
                        ui.formatKind == "v4" -> Color(0xFF22C55E)
                        else -> Color(0xFFF59E0B)
                    }
                )
            },
            title = { Text(stringResource(R.string.android_cloud_status_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.android_provider_label, ui.activeProvider.uppercase()), fontWeight = FontWeight.SemiBold)
                    Text(
                        stringResource(
                            R.string.android_status_line,
                            if (ui.isAuthenticated) stringResource(R.string.android_status_connected)
                            else stringResource(R.string.android_status_disconnected)
                        )
                    )
                    Text(stringResource(R.string.android_format_line, ui.formatKind.uppercase()))
                    Text(stringResource(R.string.android_device_line, vm.client.deviceName), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            currentProvider = ui.activeProvider,
            isAuthenticated = ui.isAuthenticated,
            initialMode = providerDialogInitialMode,
            lockedToSingleProvider = providerDialogLocked,
            initialGDriveClientId = vm.oauth.getCustomGDriveClientId(),
            initialGDriveClientSecret = vm.oauth.getCustomGDriveClientSecret(),
            initialR2 = vm.oauth.loadR2Credentials(),
            initialS3 = vm.oauth.loadS3Credentials(),
            initialWebDav = vm.oauth.loadWebDavCredentials(),
            onDismiss = { showProviderDialog = false },
            onSelectGDrive = { customCid, customSecret ->
                showProviderDialog = false
                vm.selectGDrive(customCid, customSecret)
            },
            onSelectOAuth = { prov ->
                showProviderDialog = false
                vm.selectOAuth(prov)
            },
            onSaveR2 = { acct, key, secret, bucket, endpoint ->
                showProviderDialog = false
                vm.saveR2Credentials(acct, key, secret, bucket, endpoint)
            },
            onSaveS3 = { endpoint, region, bucket, key, secret, prefix ->
                showProviderDialog = false
                vm.saveS3Credentials(endpoint, region, bucket, key, secret, prefix)
            },
            onSaveWebDav = { url, user, pass ->
                showProviderDialog = false
                vm.saveWebDavCredentials(url, user, pass)
            }
        )
    }

    val currentDetail = selectedGame
    if (currentDetail != null) {
        GameDetailScreen(
            game = currentDetail,
            client = vm.client,
            activeProvider = ui.activeProvider,
            sessions = ui.activityRows.filter { it.gameId == currentDetail.gameId },
            appStats = ui.statsByApp[currentDetail.gameId],
            onBack = { selectedGame = null }
        )
        return
    }

    val settingsBadge = ui.pendingApps.size + ui.limboProfiles.size +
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
                            text = if (ui.isAuthenticated) "${ui.activeProvider.uppercase()} • ${ui.formatKind.uppercase()}"
                            else stringResource(R.string.android_status_disconnected),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    val cloudColor = when {
                        !ui.isAuthenticated || ui.formatKind == "error" -> Color(0xFFEF4444)
                        ui.formatKind == "v4" -> Color(0xFF22C55E)
                        else -> Color(0xFFF59E0B)
                    }
                    val cloudIcon = when {
                        !ui.isAuthenticated -> Icons.Default.CloudOff
                        ui.formatKind == "v4" -> Icons.Default.CloudDone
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
            isRefreshing = ui.isBusy,
            onRefresh = { vm.refreshAll() },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
            ) {
                val isStillV3 = (ui.formatKind == "v3" || ui.formatKind == "migration_in_progress")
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
                                    Button(onClick = { vm.startMigration(ui.v3Accounts.firstOrNull() ?: "") }) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.android_resume_v4_btn))
                                    }
                                }
                            }
                        }
                    }
                } else if (ui.isAuthenticated && isStillV3) {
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
                                    text = if (ui.formatKind == "migration_in_progress") stringResource(R.string.android_transfer_pending_title)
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
                            Button(onClick = { vm.startMigration(ui.v3Accounts.firstOrNull() ?: "") }) {
                                Text(if (ui.formatKind == "migration_in_progress") stringResource(R.string.android_resume_v4_btn) else stringResource(R.string.android_migrate_to_v4))
                            }
                        }
                    }
                }

                if (ui.statusMessage.isNotBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (ui.isErrorBanner) Color(0xFF3B1518) else MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(ui.statusMessage, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            IconButton(onClick = { vm.clearStatus() }, modifier = Modifier.size(24.dp)) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.android_close), modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                when (activeTab) {
                    MainTab.Games -> GamesTab(
                        isAuthenticated = ui.isAuthenticated,
                        formatKind = ui.formatKind,
                        batteryOk = batteryOk,
                        notifGranted = notifGranted,
                        pendingAppsCount = ui.pendingApps.size,
                        limboCount = ui.limboProfiles.size,
                        games = ui.games,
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
                        onInitV4 = { vm.initV4() },
                        onSelectGame = { selectedGame = it }
                    )

                    MainTab.Stats -> StatsTab(
                        deviceName = vm.client.deviceName,
                        sessions = ui.activityRows,
                        statsByApp = ui.statsByApp,
                        gameCount = ui.games.size
                    )

                    MainTab.Settings -> SettingsTab(
                        activeProvider = ui.activeProvider,
                        isAuthenticated = ui.isAuthenticated,
                        formatKind = ui.formatKind,
                        notifGranted = notifGranted,
                        batteryOk = batteryOk,
                        cloudProfiles = ui.cloudProfiles,
                        limboProfiles = ui.limboProfiles,
                        pendingApps = ui.pendingApps,
                        approvedApps = ui.approvedApps,
                        blockedApps = ui.blockedApps,
                        wifiOnlyLargeFiles = ui.wifiOnlyLargeFiles,
                        onToggleWifiOnly = { vm.setWifiOnlyLargeFiles(it) },
                        onConfigureProvider = {
                            providerDialogInitialMode = when (ui.activeProvider.lowercase()) {
                                "gdrive", "r2", "s3", "webdav", "onedrive" -> ui.activeProvider.lowercase()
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
                        onImportMissingV3 = { vm.importMissingV3OrRescan() },
                        onMigrateV3 = { vm.startMigration(ui.v3Accounts.firstOrNull() ?: "") },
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
                            vm.assignLimboProfile(limbo, cloudProf, displayName)
                        },
                        onRenameProfile = { prof, newName ->
                            vm.renameProfile(prof, newName)
                        },
                        onApproveApp = { vm.approveApp(it) },
                        onRejectApp = { vm.rejectApp(it) },
                        onRevokeApp = { vm.revokeApp(it) },
                        onBlockApprovedApp = { vm.blockApprovedApp(it) },
                        onUnblockApp = { vm.unblockApp(it) },
                        onApproveBlockedApp = { vm.approveBlockedApp(it) }
                    )
                }
            }
        }
    }
}
