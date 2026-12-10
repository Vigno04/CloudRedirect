package com.cloudredirect.app.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import com.cloudredirect.app.core.V4CloudClient
import com.cloudredirect.app.security.AppApprovalStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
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

    companion object {
        private const val TAG = "CRBridgeV4"
        const val AUTHORITY = "com.cloudredirect.bridge"

        // Track active session start timestamps for automatic playtime logging.
        private val activeSessions = ConcurrentHashMap<String, Long>()
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("No context")
        val caller = callingPackage
        if (caller == null || !AppApprovalStore.isCallerApproved(ctx, caller, "*")) {
            throw SecurityException("Caller not approved by CloudRedirect: $caller")
        }

        val segs = uri.pathSegments
        if (segs.size < 3) throw FileNotFoundException("Invalid bridge URI: $uri")
        val kind = segs[0] // "cloud_out" or "cloud_in"
        val system = segs[1]
        val gameId = segs[2]
        val safeKey = "${system}_${gameId}".replace(Regex("[^a-zA-Z0-9._-]"), "_")

        return when (kind) {
            "cloud_out" -> {
                val f = File(ctx.cacheDir, "v4_out_$safeKey.zip")
                if (!f.isFile) throw FileNotFoundException("No cloud_out archive for $safeKey")
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            "cloud_in" -> {
                val f = File(ctx.cacheDir, "v4_in_$safeKey.zip")
                ParcelFileDescriptor.open(
                    f,
                    ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY
                )
            }
            else -> throw FileNotFoundException("Unknown path kind: $kind")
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
        return com.cloudredirect.app.core.SyncKeepAliveService.hold(ctx) {
            callInternal(ctx, method, arg, extras)
        }
    }

    private fun callInternal(ctx: android.content.Context, method: String, arg: String?, extras: Bundle?): Bundle {
        val res = Bundle()

        val system = extras?.getString("system")?.lowercase() ?: "steam"
        val localProfileId = extras?.getString("profile")
            ?: extras?.getString("account_id")
            ?: ""
        val gameId = extras?.getString("game_id")
            ?: extras?.getInt("app_id", 0)?.takeIf { it > 0 }?.toString()
            ?: arg
            ?: ""

        // 1. Caller authentication via APK signing certificate SHA-256
        val caller = callingPackage
        if (caller == null) {
            res.putBoolean("ok", false)
            res.putString("error", "Unknown caller package")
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
            // Wait up to 15 seconds for the user to tap "Approva" or "Blocca" in the notification
            // before letting the game launch without cloud saves.
            val deadlineMs = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < deadlineMs) {
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    break
                }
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

        if (gameId.isBlank()) {
            res.putBoolean("ok", false)
            res.putString("error", "Missing game_id")
            return res
        }

        val client = V4CloudClient(ctx)
        if (!client.isNativeAvailable) {
            res.putBoolean("ok", false)
            res.putString("error", "Native library not loaded")
            return res
        }

        val safeKey = "${system}_${gameId}".replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val stagingDir = File(ctx.cacheDir, "v4_stage_$safeKey").apply { mkdirs() }

        when (method) {
            "sync_pre_launch" -> {
                var cloudProfile = resolveCloudProfile(client, system, localProfileId)
                if (cloudProfile == null) {
                    // Create the pending profile marker immediately so Limbo shows it when the user
                    // taps the notification, then wait up to 30s for them to assign/create a profile
                    // before letting the game boot!
                    val pendingProfDir = File(client.v4LocalRoot, "pending_profiles/$system/$localProfileId")
                    File(pendingProfDir, gameId).mkdirs()
                    AppApprovalStore.notifyNewEmulatorProfile(ctx, system, localProfileId, gameId)

                    val deadlineMs = System.currentTimeMillis() + 30_000L
                    while (System.currentTimeMillis() < deadlineMs) {
                        try {
                            Thread.sleep(250L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (!pendingProfDir.exists()) {
                            cloudProfile = resolveCloudProfile(client, system, localProfileId)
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
                activeSessions["$system/$cloudProfile/$gameId"] = System.currentTimeMillis() / 1000L

                stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                val pullJson = runBlocking { client.pullGame(system, cloudProfile, gameId, stagingDir) }
                if (system == "steam") {
                    val gseOut = File(stagingDir, ".cloudredirect_gse/achievements.json")
                    runBlocking { client.exportGseAchievements(system, cloudProfile, gameId, gseOut) }
                }
                val outZip = File(ctx.cacheDir, "v4_out_$safeKey.zip")
                val fileCount = zipDir(stagingDir, outZip)

                res.putBoolean("ok", pullJson.optBoolean("success", false))
                res.putBoolean("has_files", fileCount > 0)
                res.putInt("file_count", fileCount)
                res.putLong("cloud_cn", pullJson.optLong("cloud_cn", 0L))
                if (fileCount > 0) {
                    res.putString("zip_uri", "content://$AUTHORITY/cloud_out/$system/$gameId")
                }
                res.putString("result_json", pullJson.toString())
                return res
            }

            "sync_post_exit" -> {
                val sessionOnly = extras?.getBoolean("session_only", false) == true
                if (sessionOnly) {
                    val cloudProfile = resolveCloudProfile(client, system, localProfileId)
                    if (cloudProfile != null) {
                        val sessionKey = "$system/$cloudProfile/$gameId"
                        val startTs = activeSessions.remove(sessionKey)
                        val endTs = System.currentTimeMillis() / 1000L
                        if (startTs != null && endTs > startTs) {
                            runBlocking {
                                client.recordSession(system, cloudProfile, gameId, startTs, endTs, caller)
                            }
                        }
                    }
                    res.putBoolean("ok", true)
                    res.putBoolean("session_only", true)
                    return res
                }

                val inZip = File(ctx.cacheDir, "v4_in_$safeKey.zip")
                if (!inZip.isFile) {
                    res.putBoolean("ok", false)
                    res.putString("error", "No cloud_in zip uploaded")
                    return res
                }

                if (client.shouldDeferForWifi(inZip.length())) {
                    res.putBoolean("ok", false)
                    res.putBoolean("deferred_wifi", true)
                    res.putString("error", ctx.getString(com.cloudredirect.app.R.string.android_bridge_deferred_wifi))
                    return res
                }

                stagingDir.deleteRecursively()
                stagingDir.mkdirs()
                unzipToDir(inZip, stagingDir)
                inZip.delete()

                // Extract GSE achievements.json out of stagingDir so it doesn't pollute game save files
                val gseDir = File(stagingDir, ".cloudredirect_gse")
                val gseAchFile = File(gseDir, "achievements.json")
                var tempGseFile: File? = null
                if (gseAchFile.isFile) {
                    val tmp = File(ctx.cacheDir, "v4_gse_$safeKey.json")
                    gseAchFile.copyTo(tmp, overwrite = true)
                    tempGseFile = tmp
                }
                if (gseDir.exists()) gseDir.deleteRecursively()

                val cloudProfile = resolveCloudProfile(client, system, localProfileId)
                if (cloudProfile == null) {
                    // Park saves safely in Limbo and notify the user to assign/create a profile!
                    val stageRes = runBlocking {
                        client.stagePendingProfileSave(system, localProfileId, gameId, stagingDir)
                    }
                    AppApprovalStore.notifyNewEmulatorProfile(ctx, system, localProfileId, gameId)
                    res.putBoolean("ok", stageRes.optBoolean("success", false))
                    res.putBoolean("staged_in_limbo", true)
                    res.putString("result_json", stageRes.toString())
                    return res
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

                // Merge GSE achievements.json into stats.json (BitwiseOr)
                tempGseFile?.let { gseFile ->
                    if (system == "steam" && gseFile.isFile) {
                        runBlocking { client.mergeGseAchievements(system, cloudProfile, gameId, gseFile) }
                    }
                    gseFile.delete()
                }

                // Record playtime session into activity/<year>.json + stats.json
                val sessionKey = "$system/$cloudProfile/$gameId"
                val startTs = activeSessions.remove(sessionKey)
                val endTs = System.currentTimeMillis() / 1000L
                if (startTs != null && endTs > startTs) {
                    runBlocking {
                        client.recordSession(system, cloudProfile, gameId, startTs, endTs, caller)
                    }
                }

                res.putBoolean("ok", pushJson.optBoolean("success", false))
                res.putBoolean("guardrail_triggered", pushJson.optBoolean("guardrail_triggered", false))
                res.putLong("new_cn", pushJson.optLong("new_cn", 0L))
                res.putString("result_json", pushJson.toString())
                return res
            }

            else -> {
                res.putBoolean("ok", false)
                res.putString("error", "Unknown method: $method")
                return res
            }
        }
    }

    private fun resolveCloudProfile(
        client: V4CloudClient,
        system: String,
        localProfileId: String
    ): String? {
        if (system == "steam") return localProfileId.ifBlank { null }
        if (localProfileId.isBlank()) return null

        val regRes = runBlocking { client.getRegistry() }
        val profiles = regRes.optJSONObject("registry")?.optJSONObject("profiles") ?: return null
        val keys = profiles.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val p = profiles.optJSONObject(k) ?: continue
            if (p.optString("system") != system) continue
            val map = p.optJSONObject("device_local_ids") ?: continue
            if (map.optString(client.deviceId) == localProfileId) {
                return p.optString("profile_id").ifBlank { null }
            }
        }
        return null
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
        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val out = File(destDir, entry.name)
                    if (out.canonicalPath.startsWith(canonicalDest)) {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { fos ->
                            var r: Int
                            while (zis.read(buf).also { r = it } != -1) fos.write(buf, 0, r)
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
