package com.cloudredirect.app.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

data class MigrationUiState(
    val running: Boolean = false,
    val pausing: Boolean = false,
    val paused: Boolean = false,
    val percent: Int = 0,
    val done: Int = 0,
    val total: Int = 0,
    val currentApp: String = "",
    val finishedOk: Boolean? = null,
    val message: String = ""
)

/**
 * Application-scoped runner for v3 -> v4 migration with clean Pause / Resume support.
 * Survives leaving MainActivity, updates SyncKeepAliveService's progress notification,
 * and stops the service cleanly on completion or pause so zero background work remains when idle.
 */
object MigrationRunner {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(MigrationUiState())
    val state: StateFlow<MigrationUiState> = _state.asStateFlow()

    @Volatile
    private var activePauseFile: File? = null

    fun pauseMigration() {
        val pf = activePauseFile ?: return
        if (!_state.value.running) return
        runCatching { pf.writeText("1") }
        _state.value = _state.value.copy(
            pausing = true,
            message = "Messa in pausa dopo il gioco corrente…"
        )
    }

    fun startMigration(ctx: Context, provider: String, steamAccountId: String, onFinished: () -> Unit) {
        if (_state.value.running) return
        val appCtx = ctx.applicationContext
        val client = V4CloudClient(appCtx)
        val progressFile = File(client.v4LocalRoot, "migration_progress.json").apply { delete() }
        val pauseFile = File(client.v4LocalRoot, "migration_pause.flag").apply { delete() }
        activePauseFile = pauseFile

        _state.value = MigrationUiState(
            running = true,
            percent = 0,
            message = "Preparazione migrazione v3 → v4…"
        )

        appScope.launch {
            SyncKeepAliveService.acquire(appCtx, "Migrazione v3 → v4 in corso…", 0)
            val poller = launch {
                while (_state.value.running) {
                    if (progressFile.isFile) {
                        runCatching {
                            val o = JSONObject(progressFile.readText())
                            val rawPct = o.optInt("percent", 0).coerceIn(0, 95)
                            val done = o.optInt("done", 0)
                            val total = o.optInt("total", 0)
                            val cur = o.optString("current_app")
                            val pct = if (total > 0) ((done * 95) / total).coerceIn(0, 95) else rawPct
                            val detail = if (_state.value.pausing) {
                                "Messa in pausa dopo App $cur…"
                            } else if (total > 0 && done >= total) {
                                "Finalizzazione migrazione v4 ($done/$total)…"
                            } else {
                                buildString {
                                    append("Migrazione v3 → v4: ")
                                    if (total > 0) append("$done/$total giochi")
                                    else append("scansione…")
                                    if (cur.isNotBlank()) append(" (App $cur)")
                                }
                            }
                            _state.value = _state.value.copy(
                                percent = pct,
                                done = done,
                                total = total,
                                currentApp = cur,
                                message = detail
                            )
                            SyncKeepAliveService.updateProgress(appCtx, detail, pct)
                        }
                    }
                    delay(400)
                }
            }

            try {
                val res = if (steamAccountId.isNotBlank()) {
                    client.migrateV3(steamAccountId, provider, progressFile, pauseFile)
                } else {
                    client.initV4(provider)
                }
                val ok = res.optBoolean("success", false)
                val wasPaused = res.optBoolean("paused", false) || pauseFile.exists()
                val migObj = res.optJSONObject("migration")
                val completedCount = migObj?.optJSONArray("completed_app_ids")?.length() ?: _state.value.done
                val pendingCount = migObj?.optJSONArray("pending_app_ids")?.length() ?: 0
                val failedCount = migObj?.optJSONArray("failed_app_ids")?.length() ?: 0
                val finalTotal = (completedCount + pendingCount).coerceAtLeast(_state.value.total)
                val finalPct = if (ok) 100 else if (finalTotal > 0) ((completedCount * 95) / finalTotal).coerceIn(0, 95) else _state.value.percent
                _state.value = _state.value.copy(
                    running = false,
                    pausing = false,
                    paused = !ok && (wasPaused || pendingCount > 0),
                    done = completedCount,
                    total = finalTotal,
                    percent = finalPct,
                    finishedOk = if (wasPaused && !ok) null else ok,
                    message = when {
                        ok -> "Migrazione a v4 completata! ($completedCount giochi)"
                        wasPaused -> "Migrazione in pausa ($completedCount/$finalTotal). Tocca Riprendi quando vuoi."
                        failedCount > 0 -> "Rate-limit Google Drive: $completedCount/$finalTotal migrati ($failedCount da riprovare). Tocca Riprendi."
                        else -> "Migrazione interrotta ($completedCount/$finalTotal). I progressi sono salvati."
                    }
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    running = false,
                    pausing = false,
                    finishedOk = false,
                    message = "Errore migrazione: ${e.message}"
                )
            } finally {
                poller.cancel()
                progressFile.delete()
                pauseFile.delete()
                activePauseFile = null
                SyncKeepAliveService.release(appCtx)
                onFinished()
            }
        }
    }

    fun clearResult() {
        if (!_state.value.running) {
            _state.value = MigrationUiState()
        }
    }
}
