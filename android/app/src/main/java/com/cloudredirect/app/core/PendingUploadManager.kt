package com.cloudredirect.app.core

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.cloudredirect.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PendingFlushSummary(
    val uploaded: Int = 0,
    val remaining: Int = 0,
    val authExpired: Boolean = false,
    val authError: String = "",
    val lastError: String = "",
    val deferredWifiCount: Int = 0,
    val guardrailCount: Int = 0,
    val conflictCount: Int = 0
)

/**
 * Coordinates automatic and manual retries for locally queued saves in [PendingUploadStore].
 * Uses Android's built-in [JobScheduler] (zero external deps) so queued saves upload automatically
 * as soon as connectivity or Wi-Fi returns, even after the app process has been killed.
 */
object PendingUploadManager {

    private const val TAG = "CRPendingUpload"
    private const val JOB_ID = 4301

    private val flushMutex = Mutex()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun scheduleRetry(ctx: Context, requireUnmetered: Boolean = false) {
        val appCtx = ctx.applicationContext
        if (PendingUploadStore.count(appCtx) == 0) {
            cancelScheduledRetry(appCtx)
            return
        }
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val netType = if (requireUnmetered) {
            JobInfo.NETWORK_TYPE_UNMETERED
        } else {
            JobInfo.NETWORK_TYPE_ANY
        }
        val jobInfo = JobInfo.Builder(
            JOB_ID,
            ComponentName(appCtx, PendingUploadJobService::class.java)
        )
            .setRequiredNetworkType(netType)
            .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build()
        runCatching { scheduler.schedule(jobInfo) }
            .onFailure { Log.w(TAG, "Failed to schedule PendingUploadJobService: ${it.message}") }
    }

    fun cancelScheduledRetry(ctx: Context) {
        val scheduler = ctx.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        runCatching { scheduler.cancel(JOB_ID) }
    }

    fun flushInBackground(ctx: Context, notifyOnRecovery: Boolean = true) {
        val appCtx = ctx.applicationContext
        bgScope.launch {
            flushAll(appCtx, V4CloudClient(appCtx), notifyOnRecovery = notifyOnRecovery)
        }
    }

    suspend fun flushSingleItem(
        ctx: Context,
        client: V4CloudClient,
        item: PendingUploadItem,
        forceBypassGuardrails: Boolean = false
    ): PendingFlushSummary = flushMutex.withLock {
        val appCtx = ctx.applicationContext
        if (!client.isNativeAvailable) {
            return@withLock PendingFlushSummary(remaining = PendingUploadStore.count(appCtx), lastError = "Native library not loaded")
        }
        if (!client.isNetworkConnected()) {
            scheduleRetry(appCtx, requireUnmetered = client.wifiOnlyLargeFiles && item.totalBytes >= client.largeFileThresholdMb * 1024L * 1024L)
            return@withLock PendingFlushSummary(
                remaining = PendingUploadStore.count(appCtx),
                lastError = appCtx.getString(R.string.android_offline_error)
            )
        }
        return@withLock SyncKeepAliveService.hold(appCtx, appCtx.getString(R.string.android_notif_uploading_pending)) {
            val outcome = pushSingleLocked(appCtx, client, item, forceBypassGuardrails)
            val remaining = PendingUploadStore.count(appCtx)
            if (outcome.uploaded) {
                SyncNotificationManager.cancelGameSyncError(appCtx, item.system, item.gameId)
                SyncNotificationManager.cancelAuthExpired(appCtx)
                client.clearAuthExpired()
            } else if (outcome.authExpired) {
                client.markAuthExpired(outcome.error)
                SyncNotificationManager.notifyAuthExpired(appCtx, client.activeProvider, outcome.error, remaining, force = true)
            } else if (!outcome.guardrailTriggered && !outcome.conflictDetected) {
                scheduleRetry(appCtx, requireUnmetered = outcome.deferredWifi)
            }
            PendingFlushSummary(
                uploaded = if (outcome.uploaded) 1 else 0,
                remaining = remaining,
                authExpired = outcome.authExpired,
                authError = if (outcome.authExpired) outcome.error else "",
                lastError = outcome.error,
                deferredWifiCount = if (outcome.deferredWifi) 1 else 0,
                guardrailCount = if (outcome.guardrailTriggered) 1 else 0,
                conflictCount = if (outcome.conflictDetected) 1 else 0
            )
        }
    }

    suspend fun flushAll(
        ctx: Context,
        client: V4CloudClient,
        notifyOnRecovery: Boolean = true
    ): PendingFlushSummary = flushMutex.withLock {
        val appCtx = ctx.applicationContext
        val items = PendingUploadStore.listAll(appCtx)
        if (items.isEmpty()) {
            cancelScheduledRetry(appCtx)
            return@withLock PendingFlushSummary()
        }
        if (!client.isNativeAvailable) {
            return@withLock PendingFlushSummary(remaining = items.size, lastError = "Native library not loaded")
        }
        if (!client.isNetworkConnected()) {
            val allWifiDeferred = items.all { client.shouldDeferForWifi(it.totalBytes) }
            scheduleRetry(appCtx, requireUnmetered = allWifiDeferred)
            return@withLock PendingFlushSummary(
                remaining = items.size,
                lastError = appCtx.getString(R.string.android_offline_error)
            )
        }

        return@withLock SyncKeepAliveService.hold(appCtx, appCtx.getString(R.string.android_notif_uploading_pending)) {
            var uploaded = 0
            var authExpired = false
            var authError = ""
            var lastError = ""
            var deferredWifiCount = 0
            var guardrailCount = 0
            var conflictCount = 0
            var retryableCount = 0

            for (item in items) {
                if (item.conflictDetected) {
                    // Cloud vs local conflicts require explicit user choice ("Keep phone" vs "Keep cloud")
                    conflictCount++
                    continue
                }
                if (item.guardrailTriggered) {
                    // Guardrail conflicts require explicit user choice ("Force upload" or discard)
                    guardrailCount++
                    continue
                }
                if (client.shouldDeferForWifi(item.totalBytes)) {
                    deferredWifiCount++
                    PendingUploadStore.recordFailure(
                        appCtx,
                        item,
                        appCtx.getString(R.string.android_bridge_deferred_wifi),
                        authError = false,
                        deferredWifi = true
                    )
                    continue
                }

                val outcome = pushSingleLocked(appCtx, client, item, forceBypassGuardrails = false)
                if (outcome.uploaded) {
                    uploaded++
                    SyncNotificationManager.cancelGameSyncError(appCtx, item.system, item.gameId)
                    SyncNotificationManager.cancelAuthExpired(appCtx)
                    client.clearAuthExpired()
                } else if (outcome.authExpired) {
                    authExpired = true
                    authError = outcome.error
                    lastError = outcome.error
                    client.markAuthExpired(outcome.error)
                    break
                } else if (outcome.conflictDetected) {
                    conflictCount++
                    lastError = outcome.error
                } else if (outcome.guardrailTriggered) {
                    guardrailCount++
                    lastError = outcome.error
                } else {
                    retryableCount++
                    lastError = outcome.error
                }
            }

            val remaining = PendingUploadStore.count(appCtx)
            if (uploaded > 0 && notifyOnRecovery) {
                SyncNotificationManager.notifyPendingUploadsRecovered(appCtx, uploaded)
            }
            if (authExpired) {
                SyncNotificationManager.notifyAuthExpired(appCtx, client.activeProvider, authError, remaining, force = false)
                cancelScheduledRetry(appCtx) // Wait for user to re-authenticate instead of spinning
            } else if (retryableCount > 0) {
                scheduleRetry(appCtx, requireUnmetered = false)
            } else if (deferredWifiCount > 0) {
                scheduleRetry(appCtx, requireUnmetered = true)
            } else {
                cancelScheduledRetry(appCtx)
            }

            PendingFlushSummary(
                uploaded = uploaded,
                remaining = remaining,
                authExpired = authExpired,
                authError = authError,
                lastError = lastError,
                deferredWifiCount = deferredWifiCount,
                guardrailCount = guardrailCount,
                conflictCount = conflictCount
            )
        }
    }

    private data class SinglePushOutcome(
        val uploaded: Boolean = false,
        val authExpired: Boolean = false,
        val guardrailTriggered: Boolean = false,
        val conflictDetected: Boolean = false,
        val deferredWifi: Boolean = false,
        val error: String = ""
    )

    private suspend fun pushSingleLocked(
        appCtx: Context,
        client: V4CloudClient,
        rawItem: PendingUploadItem,
        forceBypassGuardrails: Boolean
    ): SinglePushOutcome {
        val filesDir = PendingUploadStore.getFilesDir(appCtx, rawItem)
        if (!filesDir.isDirectory) {
            PendingUploadStore.remove(appCtx, rawItem)
            return SinglePushOutcome(uploaded = false, error = "Queued save directory missing")
        }

        var item = rawItem
        var profile = item.cloudProfile
        if (profile.isBlank()) {
            val fallback = client.resolveCloudProfileOfflineFirst(item.system, item.localProfileId, gameId = item.gameId)
            if (fallback.authExpired) {
                val err = fallback.error.ifBlank { "Authentication expired" }
                PendingUploadStore.recordFailure(appCtx, item, err, authError = true)
                return SinglePushOutcome(authExpired = true, error = err)
            }
            if (!fallback.profileId.isNullOrBlank()) {
                profile = fallback.profileId
                item = PendingUploadStore.updateCloudProfile(appCtx, item, profile)
            } else {
                val err = fallback.error.ifBlank { "Profile not mapped yet" }
                PendingUploadStore.recordFailure(appCtx, item, err, authError = false)
                return SinglePushOutcome(error = err)
            }
        }
        if (profile.isBlank()) {
            return SinglePushOutcome(error = "Missing cloud profile")
        }

        // Before pushing automatically, confront the queued local save against the current cloud HEAD.
        // If the game launched offline OR the cloud snapshot diverged since this device's base CN,
        // stop and let the user choose whether to keep the phone save or keep the cloud save.
        if (!forceBypassGuardrails) {
            val stateRes = client.fetchState(item.system, profile, item.gameId)
            if (client.isAuthExpiredResult(stateRes)) {
                val err = stateRes.optString("auth_error").ifBlank { stateRes.optString("error", "Authentication expired") }
                PendingUploadStore.recordFailure(appCtx, item, err, authError = true)
                return SinglePushOutcome(authExpired = true, error = err)
            }
            if (!stateRes.optBoolean("success", false)) {
                val err = stateRes.optString("error").ifBlank { "Could not check cloud state" }
                PendingUploadStore.recordFailure(appCtx, item, err, authError = false)
                return SinglePushOutcome(error = err)
            }
            if (stateRes.optBoolean("found", false)) {
                val stObj = stateRes.optJSONObject("state")
                val remoteCn = stObj?.optLong("cn", 0L) ?: 0L
                val remoteUpdatedAt = stObj?.optLong("updated_at", 0L) ?: 0L
                val remoteDeviceName = stObj?.optString("device_name").orEmpty()
                val remoteFileCount = stObj?.optJSONObject("files")?.length() ?: 0
                val diverged = remoteCn > 0L && (
                    item.launchedOffline ||
                        item.baseCloudCn == 0L ||
                        remoteCn != item.baseCloudCn
                    )
                if (diverged) {
                    val devLabel = remoteDeviceName.ifBlank { appCtx.getString(R.string.android_conflict_unknown_device) }
                    val summaryErr = appCtx.getString(R.string.android_conflict_short_summary, remoteCn.toString(), devLabel)
                    PendingUploadStore.recordConflict(
                        ctx = appCtx,
                        item = item,
                        cloudCn = remoteCn,
                        cloudUpdatedAt = remoteUpdatedAt,
                        cloudDeviceName = remoteDeviceName,
                        cloudFileCount = remoteFileCount,
                        summaryError = summaryErr
                    )
                    val title = SteamMetadataStore.getCachedTitle(appCtx, item.gameId)
                        ?.takeIf { it.isNotBlank() }
                        ?: "${item.system.uppercase()} ${item.gameId}"
                    SyncNotificationManager.notifySyncConflict(
                        appCtx, item.system, item.gameId, title, remoteCn, remoteDeviceName
                    )
                    Log.w(TAG, "Conflict detected for ${item.system}/$profile/${item.gameId}: local baseCn=${item.baseCloudCn} launchedOffline=${item.launchedOffline} vs cloud cn=$remoteCn ($remoteDeviceName)")
                    return SinglePushOutcome(conflictDetected = true, error = summaryErr)
                }
            }
        }

        val pushRes = client.pushGame(
            system = item.system,
            profile = profile,
            gameId = item.gameId,
            localSaveDir = filesDir,
            source = item.source,
            note = if (forceBypassGuardrails) "Manual conflict resolution from Android outbox" else "Auto-uploaded queued local save",
            force = forceBypassGuardrails
        )

        if (pushRes.optBoolean("success", false)) {
            val newCn = pushRes.optLong("new_cn", 0L)
            if (newCn > 0L) {
                client.setLastSyncedCn(item.system, profile, item.gameId, newCn)
            }
            PendingUploadStore.getGseFile(appCtx, item)?.let { gse ->
                if (item.system == "steam" && gse.isFile) {
                    runCatching { client.mergeGseAchievements(item.system, profile, item.gameId, gse) }
                }
            }
            if (item.sessionStartTs > 0L && item.sessionEndTs > item.sessionStartTs) {
                runCatching {
                    client.recordSession(item.system, profile, item.gameId, item.sessionStartTs, item.sessionEndTs, item.source)
                }
            }
            PendingUploadStore.remove(appCtx, item)
            Log.i(TAG, "Successfully uploaded queued save ${item.system}/$profile/${item.gameId} (cn=$newCn)")
            return SinglePushOutcome(uploaded = true)
        }

        val err = pushRes.optString("error").ifBlank { "Upload failed" }
        val authExp = client.isAuthExpiredResult(pushRes)
        val guardrail = pushRes.optBoolean("guardrail_triggered", false)
        PendingUploadStore.recordFailure(
            appCtx,
            item,
            error = err,
            authError = authExp,
            guardrailTriggered = guardrail,
            deferredWifi = false
        )
        if (guardrail) {
            val title = SteamMetadataStore.getCachedTitle(appCtx, item.gameId) ?: item.gameId
            SyncNotificationManager.notifyUploadQueuedError(
                appCtx, item.system, item.gameId, title, err, authExpired = false, deferredWifi = false
            )
        }
        Log.w(TAG, "Queued upload failed for ${item.system}/$profile/${item.gameId}: authExpired=$authExp guardrail=$guardrail err=$err")
        return SinglePushOutcome(
            uploaded = false,
            authExpired = authExp,
            guardrailTriggered = guardrail,
            error = err
        )
    }
}

/**
 * Android JobScheduler service that automatically retries queued saves whenever network (or Wi-Fi)
 * becomes available.
 */
class PendingUploadJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val ctx = applicationContext
        activeJob = serviceScope.launch {
            val summary = PendingUploadManager.flushAll(ctx, V4CloudClient(ctx), notifyOnRecovery = true)
            // Reschedule via JobScheduler backoff only if retryable items remain and auth isn't expired
            val needsReschedule = !summary.authExpired &&
                (summary.remaining - summary.guardrailCount - summary.conflictCount - summary.deferredWifiCount) > 0
            jobFinished(params, needsReschedule)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeJob?.cancel()
        return PendingUploadStore.count(applicationContext) > 0
    }
}
