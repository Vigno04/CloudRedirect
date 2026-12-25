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
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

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
    private val isRunningFlag = AtomicBoolean(false)

    @Volatile
    private var activePauseFile: File? = null
    @Volatile
    private var appContext: Context? = null

    fun pauseMigration() {
        val pf = activePauseFile ?: return
        if (!isRunningFlag.get()) return
        runCatching { pf.writeText("1") }
        _state.value = _state.value.copy(
            pausing = true,
            message = appContext?.getString(com.cloudredirect.app.R.string.android_mig_pausing_after_game) ?: "Pausing…"
        )
    }

    fun startMigration(ctx: Context, provider: String, steamAccountId: String, onFinished: () -> Unit) {
        if (!isRunningFlag.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        appContext = appCtx
        val client = V4CloudClient(appCtx)
        val progressFile = File(client.v4LocalRoot, "migration_progress.json").apply { delete() }
        val pauseFile = File(client.v4LocalRoot, "migration_pause.flag").apply { delete() }
        activePauseFile = pauseFile

        _state.value = MigrationUiState(
            running = true,
            percent = 0,
            message = appCtx.getString(com.cloudredirect.app.R.string.android_mig_preparing)
        )

        appScope.launch {
            SyncKeepAliveService.acquire(appCtx, appCtx.getString(com.cloudredirect.app.R.string.android_mig_in_progress), 0)
            val poller = launch {
                while (isRunningFlag.get()) {
                    if (progressFile.isFile) {
                        runCatching {
                            val o = JSONObject(progressFile.readText())
                            val rawPct = o.optInt("percent", 0).coerceIn(0, 95)
                            val done = o.optInt("done", 0)
                            val total = o.optInt("total", 0)
                            val cur = o.optString("current_app")
                            val pct = if (total > 0) ((done * 95) / total).coerceIn(0, 95) else rawPct
                            val detail = if (_state.value.pausing) {
                                appCtx.getString(com.cloudredirect.app.R.string.android_mig_pausing_after_app, cur)
                            } else if (total > 0 && done >= total) {
                                appCtx.getString(com.cloudredirect.app.R.string.android_mig_finalizing, done.toString(), total.toString())
                            } else {
                                val countPart = if (total > 0) "$done/$total" else appCtx.getString(com.cloudredirect.app.R.string.android_mig_scanning)
                                val appSuffix = if (cur.isNotBlank()) " (App $cur)" else ""
                                if (total > 0) {
                                    appCtx.getString(com.cloudredirect.app.R.string.android_mig_progress, done.toString(), total.toString(), appSuffix)
                                } else {
                                    "${appCtx.getString(com.cloudredirect.app.R.string.android_mig_in_progress)} ($countPart)$appSuffix"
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
                        ok -> appCtx.getString(com.cloudredirect.app.R.string.android_mig_completed, completedCount.toString())
                        wasPaused -> appCtx.getString(com.cloudredirect.app.R.string.android_mig_paused, completedCount.toString(), finalTotal.toString())
                        failedCount > 0 -> appCtx.getString(com.cloudredirect.app.R.string.android_mig_rate_limit, completedCount.toString(), finalTotal.toString(), failedCount.toString())
                        else -> appCtx.getString(com.cloudredirect.app.R.string.android_mig_interrupted, completedCount.toString(), finalTotal.toString())
                    }
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    running = false,
                    pausing = false,
                    finishedOk = false,
                    message = appCtx.getString(com.cloudredirect.app.R.string.android_mig_error, e.message ?: "")
                )
            } finally {
                isRunningFlag.set(false)
                poller.cancel()
                progressFile.delete()
                pauseFile.delete()
                activePauseFile = null
                SyncKeepAliveService.release(appCtx)
                withContext(Dispatchers.Main) {
                    onFinished()
                }
            }
        }
    }

    fun clearResult() {
        if (!isRunningFlag.get()) {
            _state.value = MigrationUiState()
        }
    }
}
