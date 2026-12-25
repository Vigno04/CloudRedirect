package com.cloudredirect.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudredirect.app.R
import com.cloudredirect.app.core.PendingUploadManager
import com.cloudredirect.app.core.PendingUploadStore
import com.cloudredirect.app.core.SteamMetadataStore
import com.cloudredirect.app.core.SyncNotificationManager
import com.cloudredirect.app.core.V4CloudClient
import com.cloudredirect.app.ui.model.ActivityRow
import com.cloudredirect.app.ui.model.AppStatsSummary
import com.cloudredirect.app.ui.model.GameSummary
import com.cloudredirect.app.ui.model.SnapshotRow
import com.cloudredirect.app.ui.model.extractZipSafely
import com.cloudredirect.app.ui.model.formatTs
import com.cloudredirect.app.ui.model.sanitizePathSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GameDetailScreen(
    game: GameSummary,
    client: V4CloudClient,
    activeProvider: String,
    sessions: List<ActivityRow>,
    appStats: AppStatsSummary?,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)

    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var subTab by remember { mutableStateOf(0) }
    var snapshots by remember { mutableStateOf<List<SnapshotRow>>(emptyList()) }
    var headCn by remember { mutableStateOf(game.cn) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var conflictReason by remember { mutableStateOf<String?>(null) }
    var rollbackConfirmSnap by remember { mutableStateOf<SnapshotRow?>(null) }

    val safeSystem = remember(game.system) { sanitizePathSegment(game.system) }
    val safeProfile = remember(game.profile) { sanitizePathSegment(game.profile) }
    val safeGameId = remember(game.gameId) { sanitizePathSegment(game.gameId) }

    val localManualDir = remember(safeSystem, safeProfile, safeGameId) {
        File(client.v4LocalRoot, "manual_saves/$safeSystem/$safeProfile/$safeGameId")
    }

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

    fun performPull() {
        scope.launch {
            busy = true
            withContext(Dispatchers.IO) { localManualDir.mkdirs() }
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
            withContext(Dispatchers.IO) { localManualDir.mkdirs() }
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
                val newCn = r.optLong("new_cn", 0L)
                withContext(Dispatchers.IO) {
                    if (newCn > 0L) {
                        client.setLastSyncedCn(game.system, game.profile, game.gameId, newCn, activeProvider)
                    }
                    PendingUploadStore.findForGame(ctx, game.system, game.profile, null, game.gameId)?.let {
                        PendingUploadStore.remove(ctx, it)
                    }
                    SyncNotificationManager.cancelGameSyncError(ctx, game.system, game.gameId)
                    SyncNotificationManager.cancelAuthExpired(ctx)
                    client.clearAuthExpired(activeProvider)
                }
                msg = ctx.getString(R.string.android_push_completed, newCn.toString())
                loadTimeline()
            } else if (r.optBoolean("guardrail_triggered", false)) {
                conflictReason = r.optString("error", ctx.getString(R.string.android_diff_detected))
            } else {
                val err = r.optString("error").ifBlank { "Upload failed" }
                val authExp = client.isAuthExpiredResult(r)
                withContext(Dispatchers.IO) {
                    val baseCn = client.getLastSyncedCn(game.system, game.profile, game.gameId, activeProvider)
                    PendingUploadStore.enqueueFromDir(
                        ctx = ctx,
                        system = game.system,
                        localProfileId = "",
                        cloudProfile = game.profile,
                        gameId = game.gameId,
                        source = "manual",
                        saveDir = localManualDir,
                        lastError = err,
                        authError = authExp,
                        baseCloudCn = baseCn
                    )
                    if (authExp) {
                        client.markAuthExpired(err, activeProvider)
                        SyncNotificationManager.notifyAuthExpired(ctx, activeProvider, err, force = true)
                    } else {
                        PendingUploadManager.scheduleRetry(ctx, requireUnmetered = false)
                    }
                }
                msg = ctx.getString(R.string.android_push_queued_locally, err)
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
                withContext(Dispatchers.IO) { localManualDir.mkdirs() }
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
                // Validate & extract ZIP into a staging temp directory BEFORE replacing local saves
                // so a corrupt/invalid/empty archive never destroys existing local saves.
                val extractResult = withContext(Dispatchers.IO) {
                    val tempExtractDir = File(ctx.cacheDir, "import_stage_${safeGameId}_${UUID.randomUUID().toString().take(8)}")
                    try {
                        val count = ctx.contentResolver.openInputStream(uri)?.use { ins ->
                            extractZipSafely(ins, tempExtractDir)
                        } ?: 0
                        if (count > 0) {
                            localManualDir.deleteRecursively()
                            localManualDir.parentFile?.mkdirs()
                            if (!tempExtractDir.renameTo(localManualDir)) {
                                tempExtractDir.copyRecursively(localManualDir, overwrite = true)
                                tempExtractDir.deleteRecursively()
                            }
                        }
                        Result.success(count)
                    } catch (e: Exception) {
                        Result.failure(e)
                    } finally {
                        if (tempExtractDir.exists()) tempExtractDir.deleteRecursively()
                    }
                }
                extractResult.fold(
                    onSuccess = { extracted ->
                        if (extracted > 0) {
                            performPush(force = false)
                        } else {
                            msg = ctx.getString(R.string.android_import_zip_empty)
                            busy = false
                        }
                    },
                    onFailure = { err ->
                        msg = ctx.getString(R.string.android_error_prefix, err.message ?: "Invalid ZIP")
                        busy = false
                    }
                )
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
                        val tmpDir = File(ctx.cacheDir, "rb_${safeGameId}_${UUID.randomUUID().toString().take(8)}")
                        try {
                            withContext(Dispatchers.IO) {
                                tmpDir.deleteRecursively()
                                tmpDir.mkdirs()
                            }
                            val r = client.rollbackGame(game.system, game.profile, game.gameId, snap.cn, tmpDir, activeProvider)
                            msg = if (r.optBoolean("success")) ctx.getString(R.string.android_restored_cn, snap.cn.toString(), r.optLong("new_cn").toString())
                            else ctx.getString(R.string.android_rollback_error, r.optString("error"))
                            loadTimeline()
                        } finally {
                            withContext(Dispatchers.IO) { tmpDir.deleteRecursively() }
                        }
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

    var detailCover by remember(game.system, game.gameId) {
        mutableStateOf(if (game.system == "steam") SteamMetadataStore.getMemoryBitmap(game.gameId) else null)
    }
    LaunchedEffect(game.system, game.gameId) {
        if (game.system == "steam" && detailCover == null) {
            detailCover = SteamMetadataStore.getCachedBitmap(ctx, game.gameId)
        }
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
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            val cover = detailCover
            if (cover != null) {
                Image(
                    bitmap = cover.asImageBitmap(),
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
                                    onClick = { exportZipLauncher.launch("${safeSystem}_${safeGameId}_saves.zip") },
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
