package com.cloudredirect.app.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudredirect.app.R
import com.cloudredirect.app.core.SteamMetadataStore
import com.cloudredirect.app.ui.model.GameSummary

@Composable
fun GamesTab(
    isAuthenticated: Boolean,
    authExpired: Boolean = false,
    formatKind: String,
    batteryOk: Boolean,
    notifGranted: Boolean,
    pendingAppsCount: Int,
    limboCount: Int,
    games: List<GameSummary>,
    pendingUploadGameKeys: Set<String> = emptySet(),
    onOpenProvider: () -> Unit,
    onRequestBattery: () -> Unit,
    onRequestNotif: () -> Unit,
    onGoSettings: () -> Unit,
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

        if (!isAuthenticated && !authExpired && games.isEmpty() && pendingUploadGameKeys.isEmpty()) {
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
        } else if (isAuthenticated && formatKind == "empty" && games.isEmpty()) {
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
                    val placeholderTitle = stringResource(R.string.android_steam_app_title, game.gameId)
                    var resolvedTitle by remember(game.system, game.gameId, game.title) {
                        mutableStateOf(
                            if (game.system == "steam") {
                                SteamMetadataStore.getCachedTitle(cardCtx, game.gameId) ?: game.title
                            } else game.title
                        )
                    }
                    var coverBitmap by remember(game.system, game.gameId) {
                        mutableStateOf(
                            if (game.system == "steam") SteamMetadataStore.getMemoryBitmap(game.gameId) else null
                        )
                    }
                    LaunchedEffect(game.system, game.gameId) {
                        if (game.system == "steam") {
                            if (coverBitmap == null) {
                                coverBitmap = SteamMetadataStore.getCachedBitmap(cardCtx, game.gameId)
                            }
                            val cachedName = SteamMetadataStore.getCachedTitle(cardCtx, game.gameId)
                            if (!cachedName.isNullOrBlank()) {
                                resolvedTitle = cachedName
                            }
                            val needsFetch = coverBitmap == null ||
                                (cachedName.isNullOrBlank() && (resolvedTitle == placeholderTitle || resolvedTitle == game.gameId || resolvedTitle.startsWith("Steam App ")))
                            if (needsFetch) {
                                val meta = SteamMetadataStore.fetchIfMissing(cardCtx, game.gameId)
                                if (meta.name.isNotBlank()) resolvedTitle = meta.name
                                SteamMetadataStore.getCachedBitmap(cardCtx, game.gameId)?.let { coverBitmap = it }
                            }
                        }
                    }

                    val hasPendingLocal = pendingUploadGameKeys.contains("${game.system}/${game.gameId}")
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().clickable {
                            onSelectGame(game.copy(title = resolvedTitle))
                        }
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                        if (hasPendingLocal) {
                            Text(
                                text = stringResource(R.string.android_game_pending_upload_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF38BDF8),
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp)
                            )
                        }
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
}
