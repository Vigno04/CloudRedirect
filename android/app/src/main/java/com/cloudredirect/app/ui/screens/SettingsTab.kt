package com.cloudredirect.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudredirect.app.BuildConfig
import com.cloudredirect.app.R
import com.cloudredirect.app.core.SystemIconStore
import com.cloudredirect.app.security.ApprovedApp
import com.cloudredirect.app.security.BlockedApp
import com.cloudredirect.app.security.PendingAppRequest
import com.cloudredirect.app.ui.model.CloudProfileRow
import com.cloudredirect.app.ui.model.PendingLimboProfile
import com.cloudredirect.app.ui.model.compareSemVer
import com.cloudredirect.nativecore.OkHttpCloudRedirectBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

@Composable
fun SettingsTab(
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

        item { SectionHeader(stringResource(R.string.android_network_and_policy)) }
        item {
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
                        checked = wifiOnlyLargeFiles,
                        onCheckedChange = onToggleWifiOnly
                    )
                }
            }
        }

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
                var iconBmp by remember(sys) { mutableStateOf(SystemIconStore.getMemoryIcon(sys)) }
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
                            val bmp = iconBmp
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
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
                                            val httpClient = OkHttpCloudRedirectBridge.SHARED_CLIENT.newBuilder()
                                                .connectTimeout(15, TimeUnit.SECONDS)
                                                .readTimeout(15, TimeUnit.SECONDS)
                                                .build()
                                            val req = Request.Builder()
                                                .url("https://api.github.com/repos/Vigno04/CloudRedirect/releases/latest")
                                                .header("User-Agent", "CloudRedirect-Android")
                                                .header("Accept", "application/vnd.github+json")
                                                .build()
                                            httpClient.newCall(req).execute().use { resp ->
                                                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                                                val body = resp.body?.string().orEmpty()
                                                val json = JSONObject(body)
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
                                    val url = updateDownloadUrl!!
                                    if (url.startsWith("https://", ignoreCase = true)) {
                                        runCatching {
                                            aboutCtx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                        }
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
