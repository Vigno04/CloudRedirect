package com.cloudredirect.app.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import com.cloudredirect.app.core.PendingUploadManager
import com.cloudredirect.app.core.PendingUploadStore
import com.cloudredirect.app.core.SteamMetadataStore
import com.cloudredirect.app.core.SyncKeepAliveService
import com.cloudredirect.app.core.SyncNotificationManager
import com.cloudredirect.app.core.V4CloudClient
import com.cloudredirect.app.security.AppApprovalStore
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Minimal ContentProvider bridge (`content://com.cloudredirect.bridge`) shared by
 * GameNative (Steam), Eden (Switch), and future emulators.
 *
 * Callers only send `sync_pre_launch` and `sync_post_exit` with (system, profile, game_id).
 * All caller authentication (APK cert SHA-256), profile translation, limbo staging,
 * snapshot history, and playtime tracking live inside CloudRedirect.
 */
class CloudRedirectBridgeProvider : ContentProvider() {

    private data class OutArchiveToken(
        val callerPackage: String,
        val system: String,
        val file: File,
        val expiresAtMs: Long
    )

    companion object {
        private const val TAG = "CRBridgeV4"
        const val AUTHORITY = "com.cloudredirect.bridge"

        private const val MAX_ZIP_ENTRIES = 10_000
        private const val MAX_ZIP_TOTAL_BYTES = 512L * 1024L * 1024L
        private const val OUT_TOKEN_TTL_MS = 5L * 60L * 1000L

        private val SAFE_SEGMENT_RE = Regex("^[A-Za-z0-9._-]{1,128}$")
        private val rng = SecureRandom()

        // Track active session start timestamps for automatic playtime logging.
        private val activeSessions = ConcurrentHashMap<String, Long>()
        // Track whether pre-launch actually verified/pulled cloud state for this session.
        // If false (e.g., Airplane Mode / offline launch / auth expired), post-exit confronts cloud HEAD.
        private val sessionSyncedPreLaunch = ConcurrentHashMap<String, Boolean>()
        // Opaque single-use download tokens returned by sync_pre_launch.
        private val outTokens = ConcurrentHashMap<String, OutArchiveToken>()

        internal fun isSafeBridgeSegment(seg: String): Boolean {
            if (seg.isEmpty() || seg == "." || seg == "..") return false
            if (seg.contains("..") || seg.contains('/') || seg.contains('\\') || seg.contains('\u0000') || seg.contains(':')) {
                return false
            }
            return SAFE_SEGMENT_RE.matches(seg)
        }

        /**
         * Parses modern 3-segment (`/cloud_in/<system>/<gameId>`) and legacy 2-segment
         * (`/cloud_in/<appId>`, defaulting system to `"steam"`) bridge file URIs.
         */
        internal fun parseBridgeFilePath(segs: List<String>): Triple<String, String, String>? {
            if (segs.size < 2) return null
            val kind = segs[0]
            if (kind != "cloud_in" && kind != "cloud_out") return null
            val system: String
            val gameId: String
            if (segs.size >= 3) {
                system = segs[1].lowercase()
                gameId = segs[2]
            } else {
                system = "steam"
                gameId = segs[1]
            }
            if (!isSafeBridgeSegment(system) || !isSafeBridgeSegment(gameId)) return null
            return Triple(kind, system, gameId)
        }

        private fun callerScopeHash(callerPackage: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(callerPackage.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        private fun generateToken(): String {
            val bytes = ByteArray(24)
            rng.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        private fun pruneExpiredTokens() {
            val now = System.currentTimeMillis()
            val it = outTokens.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.expiresAtMs < now) {
                    it.remove()
                    runCatching { entry.value.file.delete() }
                }
            }
        }
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("No context")
        val caller = callingPackage
            ?: throw SecurityException("Unknown caller package")
        if (AppApprovalStore.isCallerBlocked(ctx, caller)) {
            throw SecurityException("Caller is blocked by CloudRedirect: $caller")
        }

        pruneExpiredTokens()
        val segs = uri.pathSegments
        if (segs.size < 2) throw FileNotFoundException("Invalid bridge URI: $uri")
        val kind = segs[0]

        // 1. Opaque single-use token download path: /cloud_out_tok/<token>
        if (kind == "cloud_out_tok") {
            if (mode.contains('w') || mode.contains('t')) {
                throw SecurityException("cloud_out is read-only")
            }
            val token = segs[1]
            val rec = outTokens.remove(token)
                ?: throw FileNotFoundException("Unknown or expired archive token")
            if (rec.callerPackage != caller) {
                // Re-insert so another caller cannot invalidate the real caller's token
                outTokens.putIfAbsent(token, rec)
                throw SecurityException("Token does not belong to caller: $caller")
            }
            if (!AppApprovalStore.isCallerApproved(ctx, caller, rec.system)) {
                throw SecurityException("Caller not approved for system ${rec.system}: $caller")
            }
            if (!rec.file.isFile) throw FileNotFoundException("Archive file missing")
            return ParcelFileDescriptor.open(rec.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        val parsed = parseBridgeFilePath(segs)
            ?: throw SecurityException("Invalid bridge URI path: $uri")
        val (fileKind, system, gameId) = parsed
        if (!AppApprovalStore.isCallerApproved(ctx, caller, system)) {
            throw SecurityException("Caller not approved for system $system: $caller")
        }

        val scopedKey = "${callerScopeHash(caller)}_${system}_${gameId}"
        return when (fileKind) {
            "cloud_out" -> {
                if (mode.contains('w') || mode.contains('t')) {
                    throw SecurityException("cloud_out is read-only")
                }
                val f = File(ctx.cacheDir, "v4_out_$scopedKey.zip")
                if (!f.isFile) throw FileNotFoundException("No cloud_out archive for $system/$gameId")
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            "cloud_in" -> {
                if (!mode.contains('w') || mode.contains('r')) {
                    throw SecurityException("cloud_in is write-only")
                }
                val f = File(ctx.cacheDir, "v4_in_$scopedKey.zip")
                ParcelFileDescriptor.open(
                    f,
                    ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY
                )
            }
            else -> throw FileNotFoundException("Unknown path kind: $fileKind")
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return Bundle().apply { putBoolean("ok", false) }
        if (method == "ping") {
            return Bundle().apply {
                putBoolean("ok", true)
                putInt("bridge_version", 4)
                putString("app", "CloudRedirect")
            }
        }
        return SyncKeepAliveService.hold(ctx) {
            callInternal(ctx, method, arg, extras)
        }
    }

    private fun callInternal(ctx: android.content.Context, method: String, arg: String?, extras: Bundle?): Bundle {
        val res = Bundle()

        val system = (extras?.getString("system") ?: "steam").trim().lowercase()
        val localProfileId = (extras?.getString("profile")
            ?: extras?.getString("account_id")
            ?: "").trim()
        val gameId = (extras?.getString("game_id")
            ?: extras?.getInt("app_id", 0)?.takeIf { it > 0 }?.toString()
            ?: arg
            ?: "").trim()

        // 1. Validate caller authentication via APK signing certificate SHA-256
        val caller = callingPackage
        if (caller == null) {
            res.putBoolean("ok", false)
            res.putString("error", "Unknown caller package")
            return res
        }

        if (!isSafeBridgeSegment(system)) {
            res.putBoolean("ok", false)
            res.putString("error", "Invalid system identifier")
            return res
        }
        if (localProfileId.isNotEmpty() && !isSafeBridgeSegment(localProfileId)) {
            res.putBoolean("ok", false)
            res.putString("error", "Invalid profile identifier")
            return res
        }

        if (AppApprovalStore.isCallerBlocked(ctx, caller)) {
            res.putBoolean("ok", false)
            res.putBoolean("blocked", true)
            res.putString("error", ctx.getString(com.cloudredirect.app.R.string.android_bridge_blocked))
            Log.w(TAG, "Rejected blocked caller=$caller method=$method system=$system")
            return res
        }
        if (!AppApprovalStore.isCallerApproved(ctx, caller, system)) {
            AppApprovalStore.recordPendingRequest(ctx, caller, system)
            val deadlineMs = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < deadlineMs) {
                val remaining = deadlineMs - System.currentTimeMillis()
                if (remaining <= 0L) break
                AppApprovalStore.waitForDecision(caller, remaining.coerceAtMost(2_000L))
                if (AppApprovalStore.isCallerApproved(ctx, caller, system)) {
                    Log.i(TAG, "Caller=$caller approved during pre-launch wait; continuing sync")
                    break
                }
                if (AppApprovalStore.isCallerBlocked(ctx, caller)) {
                    res.putBoolean("ok", false)
                    res.putBoolean("blocked", true)
                    res.putString("error", ctx.getString(com.cloudredirect.app.R.string.android_bridge_blocked_by_user))
                    return res
                }
            }
            if (!AppApprovalStore.isCallerApproved(ctx, caller, system)) {
                res.putBoolean("ok", false)
                res.putBoolean("approval_required", true)
                res.putString("error", ctx.getString(com.cloudredirect.app.R.string.android_bridge_not_approved))
                Log.w(TAG, "Timed out waiting for approval caller=$caller method=$method system=$system")
                return res
            }
        }

        if (gameId.isBlank() || !isSafeBridgeSegment(gameId)) {
            res.putBoolean("ok", false)
            res.putString("error", "Missing or invalid game_id")
            return res
        }

        val client = V4CloudClient(ctx)
        if (!client.isNativeAvailable) {
            res.putBoolean("ok", false)
            res.putString("error", "Native library not loaded")
            return res
        }

        val subPath = extras?.getString("sub_path")
        val scopedKey = "${callerScopeHash(caller)}_${system}_${gameId}"
        val stagingDir = File(ctx.cacheDir, "v4_stage_${scopedKey}_${System.nanoTime()}")
        val displayTitle = SteamMetadataStore.getCachedTitle(ctx, gameId)
            ?.takeIf { it.isNotBlank() }
            ?: "${system.uppercase()} $gameId"

        try {
            when (method) {
                "sync_pre_launch" -> {
                    val resolution = runBlocking {
                        client.resolveCloudProfileOfflineFirst(system, localProfileId, subPath = subPath, gameId = gameId)
                    }
                    var cloudProfile = resolution.profileId

                    if (cloudProfile == null) {
                        // Do NOT treat auth-expired or offline registry errors as an unmapped new profile!
                        if (resolution.authExpired || resolution.networkError) {
                            val pendingLocal = PendingUploadStore.findForGame(ctx, system, null, localProfileId, gameId)
                            if (resolution.authExpired) {
                                client.markAuthExpired(resolution.error)
                                SyncNotificationManager.notifyAuthExpired(ctx, client.activeProvider, resolution.error)
                            }
                            if (pendingLocal != null) {
                                val pendingFiles = PendingUploadStore.getFilesDir(ctx, pendingLocal)
                                if (pendingFiles.isDirectory) {
                                    pruneExpiredTokens()
                                    val token = generateToken()
                                    val outZip = File(ctx.cacheDir, "v4_out_${scopedKey}_$token.zip")
                                    val fileCount = zipDir(pendingFiles, outZip)
                                    SyncNotificationManager.notifyPullError(
                                        ctx, system, gameId, displayTitle, resolution.error,
                                        authExpired = resolution.authExpired, usedLocalPending = fileCount > 0
                                    )
                                    res.putBoolean("ok", fileCount > 0)
                                    res.putBoolean("has_files", fileCount > 0)
                                    res.putBoolean("from_local_pending", true)
                                    res.putBoolean("auth_expired", resolution.authExpired)
                                    res.putInt("file_count", fileCount)
                                    res.putString("error", resolution.error)
                                    if (fileCount > 0) {
                                        outTokens[token] = OutArchiveToken(
                                            callerPackage = caller,
                                            system = system,
                                            file = outZip,
                                            expiresAtMs = System.currentTimeMillis() + OUT_TOKEN_TTL_MS
                                        )
                                        res.putString("zip_uri", "content://$AUTHORITY/cloud_out_tok/$token")
                                    }
                                    return res
                                }
                            }
                            SyncNotificationManager.notifyPullError(
                                ctx, system, gameId, displayTitle, resolution.error,
                                authExpired = resolution.authExpired, usedLocalPending = false
                            )
                            res.putBoolean("ok", false)
                            res.putBoolean("has_files", false)
                            res.putBoolean("auth_expired", resolution.authExpired)
                            res.putString("error", resolution.error.ifBlank { "Cloud unavailable" })
                            return res
                        }

                        if (localProfileId.isBlank()) {
                            res.putBoolean("ok", true)
                            res.putBoolean("profile_unmapped", true)
                            res.putBoolean("has_files", false)
                            return res
                        }
                        val pendingRoot = File(client.v4LocalRoot, "pending_profiles")
                        val pendingProfDir = File(pendingRoot, "$system/$localProfileId")
                        val pendingGameDir = File(pendingProfDir, gameId)
                        val canonRoot = pendingRoot.canonicalPath + File.separator
                        if (!pendingGameDir.canonicalPath.startsWith(canonRoot)) {
                            res.putBoolean("ok", false)
                            res.putString("error", "Invalid pending profile path")
                            return res
                        }
                        pendingGameDir.mkdirs()
                        AppApprovalStore.notifyNewEmulatorProfile(ctx, system, localProfileId, gameId)

                        val deadlineMs = System.currentTimeMillis() + 30_000L
                        while (System.currentTimeMillis() < deadlineMs) {
                            val remaining = deadlineMs - System.currentTimeMillis()
                            if (remaining <= 0L) break
                            AppApprovalStore.waitForProfileAssignment(system, localProfileId, remaining.coerceAtMost(2_000L))
                            if (!pendingProfDir.exists()) {
                                cloudProfile = runBlocking {
                                    client.resolveCloudProfileOfflineFirst(system, localProfileId, subPath = subPath, gameId = gameId)
                                }.profileId
                                if (cloudProfile != null) {
                                    Log.i(TAG, "Profile $system/$localProfileId assigned to '$cloudProfile' during pre-launch wait; continuing sync")
                                    break
                                }
                            }
                        }

                        if (cloudProfile == null) {
                            Log.w(TAG, "Timed out waiting for profile assignment $system/$localProfileId")
                            res.putBoolean("ok", true)
                            res.putBoolean("profile_unmapped", true)
                            res.putBoolean("has_files", false)
                            return res
                        }
                    }

                    // Start session timer for playtime tracking (Steam + Switch + emulators)
                    val sessionKey = "$system/$cloudProfile/$gameId"
                    activeSessions[sessionKey] = System.currentTimeMillis() / 1000L

                    // If this game already has a locally queued unsynced save on this device:
                    // 1. If a conflict/guardrail is awaiting user decision, NEVER overwrite local saves!
                    // 2. If online, confront it against cloud HEAD first (uploading only if safe, or flagging conflict).
                    // 3. If still offline/auth-expired, keep/serve the local save safely.
                    val existingPending = PendingUploadStore.findForGame(ctx, system, cloudProfile, localProfileId, gameId)
                    if (existingPending != null) {
                        if (existingPending.needsUserResolution) {
                            sessionSyncedPreLaunch[sessionKey] = false
                            if (existingPending.conflictDetected) {
                                SyncNotificationManager.notifySyncConflict(
                                    ctx, system, gameId, displayTitle,
                                    existingPending.conflictCloudCn, existingPending.conflictCloudDeviceName
                                )
                            } else {
                                SyncNotificationManager.notifyUploadQueuedError(
                                    ctx, system, gameId, displayTitle, existingPending.lastError,
                                    authExpired = false, deferredWifi = false
                                )
                            }
                            res.putBoolean("ok", true)
                            res.putBoolean("has_conflict", true)
                            res.putBoolean("has_files", false)
                            res.putString("error", existingPending.lastError)
                            return res
                        }

                        var stillPending: com.cloudredirect.app.core.PendingUploadItem? = existingPending
                        if (client.isNetworkConnected() && !client.shouldDeferForWifi(existingPending.totalBytes)) {
                            val flushRes = runBlocking { PendingUploadManager.flushSingleItem(ctx, client, existingPending) }
                            if (flushRes.conflictCount > 0 || flushRes.guardrailCount > 0) {
                                sessionSyncedPreLaunch[sessionKey] = false
                                res.putBoolean("ok", true)
                                res.putBoolean("has_conflict", true)
                                res.putBoolean("has_files", false)
                                res.putString("error", flushRes.lastError)
                                return res
                            }
                            stillPending = if (flushRes.uploaded > 0) null
                            else PendingUploadStore.findForGame(ctx, system, cloudProfile, localProfileId, gameId)
                        }
                        if (stillPending != null) {
                            sessionSyncedPreLaunch[sessionKey] = false
                            val pendingFiles = PendingUploadStore.getFilesDir(ctx, stillPending)
                            val offlineNow = !client.isNetworkConnected()
                            SyncNotificationManager.notifyPullError(
                                ctx, system, gameId, displayTitle,
                                stillPending.lastError.ifBlank { ctx.getString(com.cloudredirect.app.R.string.android_offline_error) },
                                authExpired = stillPending.authError,
                                usedLocalPending = true
                            )
                            if (offlineNow && system == "steam") {
                                res.putBoolean("ok", true)
                                res.putBoolean("offline", true)
                                res.putBoolean("from_local_pending", true)
                                res.putBoolean("has_files", false)
                                return res
                            }
                            if (pendingFiles.isDirectory) {
                                pruneExpiredTokens()
                                val token = generateToken()
                                val outZip = File(ctx.cacheDir, "v4_out_${scopedKey}_$token.zip")
                                val fileCount = zipDir(pendingFiles, outZip)
                                Log.i(TAG, "Serving locally queued unsynced save for $sessionKey ($fileCount files)")
                                res.putBoolean("ok", true)
                                res.putBoolean("has_files", fileCount > 0)
                                res.putBoolean("from_local_pending", true)
                                res.putBoolean("auth_expired", stillPending.authError)
                                res.putInt("file_count", fileCount)
                                if (fileCount > 0) {
                                    outTokens[token] = OutArchiveToken(
                                        callerPackage = caller,
                                        system = system,
                                        file = outZip,
                                        expiresAtMs = System.currentTimeMillis() + OUT_TOKEN_TTL_MS
                                    )
                                    res.putString("zip_uri", "content://$AUTHORITY/cloud_out_tok/$token")
                                }
                                return res
                            }
                        }
                    }

                    // Offline fast-path (e.g., Airplane Mode): do NOT wait for network timeouts,
                    // preserve local device files untouched, and mark this session as launched offline
                    // so post-exit will confront the cloud on next reconnect.
                    if (!client.isNetworkConnected()) {
                        val offlineMsg = ctx.getString(com.cloudredirect.app.R.string.android_offline_error)
                        sessionSyncedPreLaunch[sessionKey] = false
                        SyncNotificationManager.notifyPullError(
                            ctx, system, gameId, displayTitle, offlineMsg,
                            authExpired = false, usedLocalPending = false
                        )
                        res.putBoolean("ok", true)
                        res.putBoolean("offline", true)
                        res.putBoolean("has_files", false)
                        res.putString("error", offlineMsg)
                        return res
                    }

                    stagingDir.mkdirs()

                    val pullJson = runBlocking { client.pullGame(system, cloudProfile, gameId, stagingDir) }
                    val pullOk = pullJson.optBoolean("success", false)
                    val pullErr = pullJson.optString("error")
                    val pullAuthExp = !pullOk && client.isAuthExpiredResult(pullJson)
                    val pullCloudCn = pullJson.optLong("cloud_cn", 0L)
                    val pullNotFound = !pullOk && pullErr.contains("Cloud state not found", ignoreCase = true)

                    if (pullOk) {
                        sessionSyncedPreLaunch[sessionKey] = true
                        if (pullCloudCn > 0L) {
                            client.setLastSyncedCn(system, cloudProfile, gameId, pullCloudCn)
                        }
                        client.clearAuthExpired()
                        SyncNotificationManager.cancelAuthExpired(ctx)
                        SyncNotificationManager.cancelGameSyncError(ctx, system, gameId)
                        if (system == "steam") {
                            val gseOut = File(stagingDir, ".cloudredirect_gse/achievements.json")
                            runBlocking { client.exportGseAchievements(system, cloudProfile, gameId, gseOut) }
                        }
                        if (PendingUploadStore.count(ctx) > 0) {
                            PendingUploadManager.flushInBackground(ctx, notifyOnRecovery = true)
                        }
                    } else if (pullNotFound) {
                        sessionSyncedPreLaunch[sessionKey] = true
                    } else if (pullAuthExp) {
                        sessionSyncedPreLaunch[sessionKey] = false
                        client.markAuthExpired(pullErr)
                        SyncNotificationManager.notifyAuthExpired(ctx, client.activeProvider, pullErr)
                        SyncNotificationManager.notifyPullError(
                            ctx, system, gameId, displayTitle, pullErr,
                            authExpired = true, usedLocalPending = false
                        )
                    } else if (pullErr.isNotBlank()) {
                        sessionSyncedPreLaunch[sessionKey] = false
                        SyncNotificationManager.notifyPullError(
                            ctx, system, gameId, displayTitle, pullErr,
                            authExpired = false, usedLocalPending = false
                        )
                    }

                    pruneExpiredTokens()
                    val token = generateToken()
                    val outZip = File(ctx.cacheDir, "v4_out_${scopedKey}_$token.zip")
                    val fileCount = zipDir(stagingDir, outZip)

                    res.putBoolean("ok", pullOk)
                    res.putBoolean("has_files", fileCount > 0)
                    res.putBoolean("auth_expired", pullAuthExp)
                    if (!pullOk && pullErr.isNotBlank()) res.putString("error", pullErr)
                    res.putInt("file_count", fileCount)
                    res.putLong("cloud_cn", pullJson.optLong("cloud_cn", 0L))
                    if (fileCount > 0) {
                        outTokens[token] = OutArchiveToken(
                            callerPackage = caller,
                            system = system,
                            file = outZip,
                            expiresAtMs = System.currentTimeMillis() + OUT_TOKEN_TTL_MS
                        )
                        res.putString("zip_uri", "content://$AUTHORITY/cloud_out_tok/$token")
                    }
                    res.putString("result_json", pullJson.toString())
                    return res
                }

                "sync_post_exit" -> {
                    val sessionOnly = extras?.getBoolean("session_only", false) == true
                    if (sessionOnly) {
                        val resolution = runBlocking {
                            client.resolveCloudProfileOfflineFirst(system, localProfileId, subPath = subPath, gameId = gameId)
                        }
                        val cloudProfile = resolution.profileId
                        if (cloudProfile != null) {
                            val sessionKey = "$system/$cloudProfile/$gameId"
                            val startTs = activeSessions.remove(sessionKey)
                            sessionSyncedPreLaunch.remove(sessionKey)
                            val endTs = System.currentTimeMillis() / 1000L
                            if (startTs != null && endTs > startTs) {
                                val sRes = runBlocking {
                                    client.recordSession(system, cloudProfile, gameId, startTs, endTs, caller)
                                }
                                if (!sRes.optBoolean("success", false) && client.isAuthExpiredResult(sRes)) {
                                    val err = sRes.optString("error", "Authentication expired")
                                    client.markAuthExpired(err)
                                    SyncNotificationManager.notifyAuthExpired(ctx, client.activeProvider, err)
                                }
                            }
                        }
                        res.putBoolean("ok", true)
                        res.putBoolean("session_only", true)
                        return res
                    }

                    val inZip = File(ctx.cacheDir, "v4_in_$scopedKey.zip")
                    if (!inZip.isFile) {
                        res.putBoolean("ok", false)
                        res.putString("error", "No cloud_in zip uploaded")
                        return res
                    }

                    val deferredForWifi = client.shouldDeferForWifi(inZip.length())

                    stagingDir.mkdirs()
                    try {
                        unzipToDir(inZip, stagingDir)
                    } catch (e: IOException) {
                        res.putBoolean("ok", false)
                        res.putString("error", "Invalid upload archive: ${e.message}")
                        return res
                    } finally {
                        inZip.delete()
                    }

                    // Extract GSE achievements.json out of stagingDir so it doesn't pollute game save files
                    val gseDir = File(stagingDir, ".cloudredirect_gse")
                    val gseAchFile = File(gseDir, "achievements.json")
                    var tempGseFile: File? = null
                    try {
                        if (gseAchFile.isFile) {
                            val tmp = File(ctx.cacheDir, "v4_gse_${scopedKey}_${System.nanoTime()}.json")
                            gseAchFile.copyTo(tmp, overwrite = true)
                            tempGseFile = tmp
                        }
                        if (gseDir.exists()) gseDir.deleteRecursively()

                        val resolution = runBlocking {
                            client.resolveCloudProfileOfflineFirst(system, localProfileId, subPath = subPath, gameId = gameId)
                        }
                        val cloudProfile = resolution.profileId
                        val sessionKey = if (cloudProfile != null) "$system/$cloudProfile/$gameId" else null
                        val startTs = if (sessionKey != null) activeSessions.remove(sessionKey) ?: 0L else 0L
                        val launchedOffline = if (sessionKey != null) (sessionSyncedPreLaunch.remove(sessionKey) != true) else true
                        val baseCn = if (cloudProfile != null) client.getLastSyncedCn(system, cloudProfile, gameId) else 0L
                        val endTs = if (startTs > 0L) System.currentTimeMillis() / 1000L else 0L

                        // Case A: Offline fast-path (e.g., Airplane Mode) -> save locally right away,
                        // notify the user immediately, and confront with cloud on next reconnect!
                        if (!client.isNetworkConnected()) {
                            val offlineMsg = ctx.getString(com.cloudredirect.app.R.string.android_offline_error)
                            PendingUploadStore.enqueueFromDir(
                                ctx = ctx,
                                system = system,
                                localProfileId = localProfileId,
                                cloudProfile = cloudProfile.orEmpty(),
                                gameId = gameId,
                                source = caller,
                                saveDir = stagingDir,
                                gseFile = tempGseFile,
                                lastError = offlineMsg,
                                authError = false,
                                deferredWifi = deferredForWifi,
                                sessionStartTs = startTs,
                                sessionEndTs = endTs,
                                baseCloudCn = baseCn,
                                launchedOffline = launchedOffline
                            )
                            PendingUploadManager.scheduleRetry(ctx, requireUnmetered = deferredForWifi)
                            SyncNotificationManager.notifyUploadQueuedError(
                                ctx, system, gameId, displayTitle, offlineMsg,
                                authExpired = false, deferredWifi = false
                            )
                            Log.w(TAG, "Offline during sync_post_exit for $system/$cloudProfile/$gameId -- saved durably in PendingUploadStore")
                            res.putBoolean("ok", false)
                            res.putBoolean("offline", true)
                            res.putBoolean("saved_locally", true)
                            res.putBoolean("queued_for_upload", true)
                            res.putString("error", offlineMsg)
                            return res
                        }

                        // Case B: Deferred for Wi-Fi -> store durably in PendingUploadStore (never leave in cacheDir!)
                        if (deferredForWifi) {
                            val wifiMsg = ctx.getString(com.cloudredirect.app.R.string.android_bridge_deferred_wifi)
                            PendingUploadStore.enqueueFromDir(
                                ctx = ctx,
                                system = system,
                                localProfileId = localProfileId,
                                cloudProfile = cloudProfile.orEmpty(),
                                gameId = gameId,
                                source = caller,
                                saveDir = stagingDir,
                                gseFile = tempGseFile,
                                lastError = wifiMsg,
                                authError = false,
                                deferredWifi = true,
                                sessionStartTs = startTs,
                                sessionEndTs = endTs,
                                baseCloudCn = baseCn,
                                launchedOffline = launchedOffline
                            )
                            PendingUploadManager.scheduleRetry(ctx, requireUnmetered = true)
                            SyncNotificationManager.notifyUploadQueuedError(
                                ctx, system, gameId, displayTitle, wifiMsg,
                                authExpired = false, deferredWifi = true
                            )
                            res.putBoolean("ok", true)
                            res.putBoolean("saved_locally", true)
                            res.putBoolean("queued_for_upload", true)
                            res.putBoolean("deferred_wifi", true)
                            res.putString("error", wifiMsg)
                            return res
                        }

                        // Case C: Profile could not be resolved because auth expired or device is offline ->
                        // preserve save durably in PendingUploadStore instead of dumping into unmapped limbo!
                        if (cloudProfile == null && (resolution.authExpired || resolution.networkError)) {
                            val reason = resolution.error.ifBlank {
                                if (resolution.authExpired) "Authentication expired" else "Cloud unreachable"
                            }
                            PendingUploadStore.enqueueFromDir(
                                ctx = ctx,
                                system = system,
                                localProfileId = localProfileId,
                                cloudProfile = "",
                                gameId = gameId,
                                source = caller,
                                saveDir = stagingDir,
                                gseFile = tempGseFile,
                                lastError = reason,
                                authError = resolution.authExpired,
                                sessionStartTs = startTs,
                                sessionEndTs = endTs,
                                baseCloudCn = baseCn,
                                launchedOffline = launchedOffline
                            )
                            if (resolution.authExpired) {
                                client.markAuthExpired(reason)
                                SyncNotificationManager.notifyAuthExpired(ctx, client.activeProvider, reason, force = true)
                            } else {
                                PendingUploadManager.scheduleRetry(ctx, requireUnmetered = false)
                            }
                            SyncNotificationManager.notifyUploadQueuedError(
                                ctx, system, gameId, displayTitle, reason,
                                authExpired = resolution.authExpired, deferredWifi = false
                            )
                            res.putBoolean("ok", false)
                            res.putBoolean("saved_locally", true)
                            res.putBoolean("queued_for_upload", true)
                            res.putBoolean("auth_expired", resolution.authExpired)
                            res.putString("error", reason)
                            return res
                        }

                        // Case D: Genuinely unmapped emulator profile -> stage in limbo
                        if (cloudProfile == null) {
                            val stageRes = runBlocking {
                                client.stagePendingProfileSave(system, localProfileId, gameId, stagingDir)
                            }
                            AppApprovalStore.notifyNewEmulatorProfile(ctx, system, localProfileId, gameId)
                            res.putBoolean("ok", stageRes.optBoolean("success", false))
                            res.putBoolean("staged_in_limbo", true)
                            res.putString("result_json", stageRes.toString())
                            return res
                        }

                        // Case E: If this session started offline (e.g. Airplane Mode was turned off mid-game),
                        // check cloud HEAD before overwriting so we confront the user instead of clobbering PC saves!
                        if (launchedOffline) {
                            val stateRes = runBlocking { client.fetchState(system, cloudProfile, gameId) }
                            if (stateRes.optBoolean("success", false) && stateRes.optBoolean("found", false)) {
                                val stObj = stateRes.optJSONObject("state")
                                val remoteCn = stObj?.optLong("cn", 0L) ?: 0L
                                if (remoteCn > 0L) {
                                    val remoteUpdatedAt = stObj?.optLong("updated_at", 0L) ?: 0L
                                    val remoteDeviceName = stObj?.optString("device_name").orEmpty()
                                    val remoteFileCount = stObj?.optJSONObject("files")?.length() ?: 0
                                    val devLabel = remoteDeviceName.ifBlank {
                                        ctx.getString(com.cloudredirect.app.R.string.android_conflict_unknown_device)
                                    }
                                    val conflictMsg = ctx.getString(
                                        com.cloudredirect.app.R.string.android_conflict_short_summary,
                                        remoteCn.toString(),
                                        devLabel
                                    )
                                    val queuedItem = PendingUploadStore.enqueueFromDir(
                                        ctx = ctx,
                                        system = system,
                                        localProfileId = localProfileId,
                                        cloudProfile = cloudProfile,
                                        gameId = gameId,
                                        source = caller,
                                        saveDir = stagingDir,
                                        gseFile = tempGseFile,
                                        lastError = conflictMsg,
                                        authError = false,
                                        sessionStartTs = startTs,
                                        sessionEndTs = endTs,
                                        baseCloudCn = baseCn,
                                        launchedOffline = true
                                    )
                                    if (queuedItem != null) {
                                        PendingUploadStore.recordConflict(
                                            ctx = ctx,
                                            item = queuedItem,
                                            cloudCn = remoteCn,
                                            cloudUpdatedAt = remoteUpdatedAt,
                                            cloudDeviceName = remoteDeviceName,
                                            cloudFileCount = remoteFileCount,
                                            summaryError = conflictMsg
                                        )
                                    }
                                    SyncNotificationManager.notifySyncConflict(
                                        ctx, system, gameId, displayTitle, remoteCn, remoteDeviceName
                                    )
                                    res.putBoolean("ok", false)
                                    res.putBoolean("has_conflict", true)
                                    res.putBoolean("saved_locally", true)
                                    res.putBoolean("queued_for_upload", true)
                                    res.putString("error", conflictMsg)
                                    return res
                                }
                            }
                        }

                        val pushJson = runBlocking {
                            client.pushGame(
                                system = system,
                                profile = cloudProfile,
                                gameId = gameId,
                                localSaveDir = stagingDir,
                                source = caller
                            )
                        }

                        val pushOk = pushJson.optBoolean("success", false)
                        if (pushOk) {
                            val newCn = pushJson.optLong("new_cn", 0L)
                            if (newCn > 0L) {
                                client.setLastSyncedCn(system, cloudProfile, gameId, newCn)
                            }
                            // Clear any previously queued pending upload for this game now that cloud has latest
                            PendingUploadStore.findForGame(ctx, system, cloudProfile, localProfileId, gameId)?.let {
                                PendingUploadStore.remove(ctx, it)
                            }
                            client.clearAuthExpired()
                            SyncNotificationManager.cancelAuthExpired(ctx)
                            SyncNotificationManager.cancelGameSyncError(ctx, system, gameId)

                            tempGseFile?.let { gseFile ->
                                if (system == "steam" && gseFile.isFile) {
                                    runBlocking { client.mergeGseAchievements(system, cloudProfile, gameId, gseFile) }
                                }
                            }
                            if (startTs > 0L && endTs > startTs) {
                                runBlocking {
                                    client.recordSession(system, cloudProfile, gameId, startTs, endTs, caller)
                                }
                            }
                            // Piggyback flush of any other previously queued saves now that cloud is healthy
                            if (PendingUploadStore.count(ctx) > 0) {
                                PendingUploadManager.flushInBackground(ctx, notifyOnRecovery = true)
                            }

                            res.putBoolean("ok", true)
                            res.putLong("new_cn", newCn)
                            res.putString("result_json", pushJson.toString())
                            return res
                        }

                        // Case F: Push failed (auth expired, offline, server error, or guardrail conflict) ->
                        // ALWAYS keep the save safely on this device in PendingUploadStore and notify the user!
                        val err = pushJson.optString("error").ifBlank { "Cloud upload failed" }
                        val authExp = client.isAuthExpiredResult(pushJson)
                        val guardrail = pushJson.optBoolean("guardrail_triggered", false)

                        PendingUploadStore.enqueueFromDir(
                            ctx = ctx,
                            system = system,
                            localProfileId = localProfileId,
                            cloudProfile = cloudProfile,
                            gameId = gameId,
                            source = caller,
                            saveDir = stagingDir,
                            gseFile = tempGseFile,
                            lastError = err,
                            authError = authExp,
                            guardrailTriggered = guardrail,
                            sessionStartTs = startTs,
                            sessionEndTs = endTs,
                            baseCloudCn = baseCn,
                            launchedOffline = launchedOffline
                        )
                        Log.w(TAG, "Push failed for $system/$cloudProfile/$gameId (authExp=$authExp guardrail=$guardrail): $err -- kept safely in PendingUploadStore")

                        if (authExp) {
                            client.markAuthExpired(err)
                            SyncNotificationManager.notifyAuthExpired(ctx, client.activeProvider, err, force = true)
                        } else if (!guardrail) {
                            PendingUploadManager.scheduleRetry(ctx, requireUnmetered = false)
                        }
                        SyncNotificationManager.notifyUploadQueuedError(
                            ctx, system, gameId, displayTitle, err,
                            authExpired = authExp, deferredWifi = false
                        )

                        res.putBoolean("ok", false)
                        res.putBoolean("saved_locally", true)
                        res.putBoolean("queued_for_upload", true)
                        res.putBoolean("auth_expired", authExp)
                        res.putBoolean("guardrail_triggered", guardrail)
                        res.putString("error", err)
                        res.putString("result_json", pushJson.toString())
                        return res
                    } finally {
                        tempGseFile?.delete()
                    }
                }

                else -> {
                    res.putBoolean("ok", false)
                    res.putString("error", "Unknown method: $method")
                    return res
                }
            }
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private fun zipDir(rootDir: File, outZip: File): Int {
        var count = 0
        val buf = ByteArray(8192)
        ZipOutputStream(FileOutputStream(outZip)).use { zos ->
            rootDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(rootDir).path.replace('\\', '/')
                zos.putNextEntry(ZipEntry(rel))
                FileInputStream(f).use { fis ->
                    var r: Int
                    while (fis.read(buf).also { r = it } != -1) zos.write(buf, 0, r)
                }
                zos.closeEntry()
                count++
            }
        }
        if (count == 0) outZip.delete()
        return count
    }

    private fun unzipToDir(zipFile: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath + File.separator
        val buf = ByteArray(8192)
        var entryCount = 0
        var totalBytes = 0L
        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw IOException("Archive exceeds maximum entry count ($MAX_ZIP_ENTRIES)")
                }
                if (!entry.isDirectory) {
                    val out = File(destDir, entry.name)
                    if (!out.canonicalPath.startsWith(canonicalDest)) {
                        throw IOException("Illegal path in archive: ${entry.name}")
                    }
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos ->
                        var r: Int
                        while (zis.read(buf).also { r = it } != -1) {
                            totalBytes += r
                            if (totalBytes > MAX_ZIP_TOTAL_BYTES) {
                                throw IOException("Archive exceeds maximum uncompressed size")
                            }
                            fos.write(buf, 0, r)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
