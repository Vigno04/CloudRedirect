package com.cloudredirect.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.cloudredirect.nativecore.CloudRedirectNative
import com.cloudredirect.nativecore.OkHttpCloudRedirectBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Kotlin wrapper around CloudRedirect's native v4 C++ engine (libcloud_redirect_android.so).
 */
class V4CloudClient(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences("cloudredirect_v4", Context.MODE_PRIVATE)

    companion object {
        @Volatile
        private var nativeInitialized = false
        private val initLock = Any()
        private val deviceIdLock = Any()

        private fun sanitizeKey(raw: String): String =
            raw.lowercase().replace(Regex("[^a-z0-9_-]"), "_").ifBlank { "default" }

        internal fun writeTextAtomically(target: File, text: String, ownerOnly: Boolean = false) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
            try {
                tmp.writeText(text, Charsets.UTF_8)
                if (ownerOnly) {
                    tmp.setReadable(false, false)
                    tmp.setReadable(true, true)
                    tmp.setWritable(false, false)
                    tmp.setWritable(true, true)
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    if (ownerOnly) {
                        target.setReadable(false, false)
                        target.setReadable(true, true)
                        target.setWritable(false, false)
                        target.setWritable(true, true)
                    }
                    tmp.delete()
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
    }

    val isNativeAvailable: Boolean get() = CloudRedirectNative.isLoaded

    val v4LocalRoot: File
        get() = File(appContext.filesDir, "v4_storage").apply { mkdirs() }

    private fun gamesCacheFile(provider: String): File =
        File(v4LocalRoot, "cache_games_${sanitizeKey(provider)}.json")

    fun loadCachedGamesJson(provider: String = activeProvider): JSONArray? {
        val f = gamesCacheFile(provider)
        if (!f.isFile) return null
        return runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveCachedGamesJson(provider: String = activeProvider, arr: JSONArray) {
        runCatching {
            writeTextAtomically(gamesCacheFile(provider), arr.toString())
        }
    }

    val activeProvider: String
        get() = prefs.getString("active_provider", "gdrive") ?: "gdrive"

    fun setActiveProvider(provider: String) {
        prefs.edit().putString("active_provider", provider).apply()
    }

    var wifiOnlyLargeFiles: Boolean
        get() = prefs.getBoolean("wifi_only_large_files", false)
        set(value) { prefs.edit().putBoolean("wifi_only_large_files", value).apply() }

    var largeFileThresholdMb: Int
        get() = prefs.getInt("large_file_threshold_mb", 10)
        set(value) { prefs.edit().putInt("large_file_threshold_mb", value.coerceIn(1, 500)).apply() }

    fun isOnWifi(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun shouldDeferForWifi(bytes: Long): Boolean {
        if (!wifiOnlyLargeFiles) return false
        if (bytes < largeFileThresholdMb * 1024L * 1024L) return false
        return !isOnWifi()
    }

    val deviceId: String
        get() {
            val fast = prefs.getString("device_id", null)
            if (!fast.isNullOrBlank()) return fast
            synchronized(deviceIdLock) {
                val existing = prefs.getString("device_id", null)
                if (!existing.isNullOrBlank()) return existing
                val generated = "android-${UUID.randomUUID().toString().take(8)}"
                prefs.edit().putString("device_id", generated).apply()
                return generated
            }
        }

    val deviceName: String
        get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun ensureInitialized() {
        if (nativeInitialized || !CloudRedirectNative.isLoaded) return
        synchronized(initLock) {
            if (nativeInitialized || !CloudRedirectNative.isLoaded) return
            // jni_bridge sets XDG_CONFIG_HOME = configDir, and C++ appends "/CloudRedirect/".
            File(appContext.filesDir, "CloudRedirect").mkdirs()
            nativeInitialized = CloudRedirectNative.nativeInit(
                appContext.filesDir.absolutePath,
                OkHttpCloudRedirectBridge()
            )
        }
    }

    private suspend fun runCmd(command: String, vararg args: String): JSONObject =
        withContext(Dispatchers.IO) {
            if (!CloudRedirectNative.isLoaded) {
                return@withContext JSONObject().apply {
                    put("success", false)
                    put("error", "Native library not loaded")
                }
            }
            ensureInitialized()
            val raw = CloudRedirectNative.nativeRunCommand(command, args.toList().toTypedArray())
            runCatching { JSONObject(raw) }.getOrElse {
                JSONObject().apply {
                    put("success", false)
                    put("error", "Invalid native JSON: ${raw.take(200)}")
                }
            }
        }

    suspend fun authStatus(provider: String = activeProvider): JSONObject =
        runCmd("auth-status", provider)

    suspend fun detectFormat(provider: String = activeProvider): JSONObject =
        runCmd("v4-detect-format", provider)

    suspend fun initV4(provider: String = activeProvider): JSONObject =
        runCmd("v4-init", provider, deviceId, deviceName, "android")

    suspend fun getRegistry(provider: String = activeProvider): JSONObject =
        runCmd("v4-get-registry", provider)

    suspend fun listGames(provider: String = activeProvider, forceRescan: Boolean = false): JSONObject =
        if (forceRescan) runCmd("v4-list-games", provider, "rescan")
        else runCmd("v4-list-games", provider)

    suspend fun discoverV3Games(provider: String = activeProvider): JSONObject =
        runCmd("discover-cloud-games", provider)

    suspend fun fetchState(
        system: String,
        profile: String,
        gameId: String,
        provider: String = activeProvider
    ): JSONObject = runCmd("v4-fetch-state", provider, system, profile, gameId)

    suspend fun pullGame(
        system: String,
        profile: String,
        gameId: String,
        localSaveDir: File,
        provider: String = activeProvider
    ): JSONObject = runCmd(
        "v4-pull", provider, system, profile, gameId,
        localSaveDir.absolutePath, v4LocalRoot.absolutePath
    )

    suspend fun pushGame(
        system: String,
        profile: String,
        gameId: String,
        localSaveDir: File,
        source: String,
        note: String = "",
        force: Boolean = false,
        provider: String = activeProvider
    ): JSONObject = runCmd(
        "v4-push", provider, system, profile, gameId,
        localSaveDir.absolutePath, v4LocalRoot.absolutePath,
        deviceId, deviceName, "android", source, note, if (force) "1" else "0"
    )

    suspend fun rollbackGame(
        system: String,
        profile: String,
        gameId: String,
        targetCn: Long,
        localSaveDir: File,
        provider: String = activeProvider
    ): JSONObject = runCmd(
        "v4-rollback", provider, system, profile, gameId, targetCn.toString(),
        localSaveDir.absolutePath, v4LocalRoot.absolutePath,
        deviceId, deviceName, "android"
    )

    suspend fun pinSnapshot(
        system: String,
        profile: String,
        gameId: String,
        targetCn: Long,
        pinned: Boolean,
        provider: String = activeProvider
    ): JSONObject = runCmd(
        "v4-pin-snapshot", provider, system, profile, gameId,
        targetCn.toString(), if (pinned) "1" else "0"
    )

    suspend fun stagePendingProfileSave(
        system: String,
        localProfileId: String,
        gameId: String,
        sourceSaveDir: File
    ): JSONObject = runCmd(
        "v4-stage-pending-profile", v4LocalRoot.absolutePath,
        system, localProfileId, gameId, sourceSaveDir.absolutePath
    )

    suspend fun listPendingProfiles(): JSONObject =
        runCmd("v4-list-pending-profiles", v4LocalRoot.absolutePath)

    suspend fun assignPendingProfile(
        system: String,
        localProfileId: String,
        cloudProfileId: String,
        displayName: String,
        provider: String = activeProvider
    ): JSONObject = runCmd(
        "v4-assign-pending-profile", provider, v4LocalRoot.absolutePath,
        system, localProfileId, cloudProfileId, displayName,
        deviceId, deviceName, "android"
    )

    suspend fun renameProfile(
        system: String,
        profileId: String,
        newDisplayName: String,
        provider: String = activeProvider
    ): JSONObject = runCmd(
        "v4-rename-profile", provider, system, profileId, newDisplayName
    )

    suspend fun recordSession(
        system: String,
        profile: String,
        gameId: String,
        startTs: Long,
        endTs: Long,
        source: String,
        provider: String = activeProvider
    ): JSONObject = runCmd(
        "v4-record-session", provider, system, profile, v4LocalRoot.absolutePath,
        gameId, startTs.toString(), endTs.toString(), deviceId, "android", source
    )

    suspend fun getActivity(
        system: String,
        profile: String,
        year: Int,
        provider: String = activeProvider
    ): JSONObject = runCmd("v4-get-activity", provider, system, profile, year.toString())

    suspend fun getProfileStats(
        system: String,
        profile: String,
        provider: String = activeProvider
    ): JSONObject = runCmd("v4-get-stats", provider, system, profile)

    suspend fun mergeGseAchievements(
        system: String,
        profile: String,
        gameId: String,
        gseJsonFile: File,
        provider: String = activeProvider
    ): JSONObject = runCmd("v4-merge-gse-achievements", provider, system, profile, gameId, gseJsonFile.absolutePath)

    suspend fun exportGseAchievements(
        system: String,
        profile: String,
        gameId: String,
        outFile: File,
        provider: String = activeProvider
    ): JSONObject = runCmd("v4-export-gse-achievements", provider, system, profile, gameId, outFile.absolutePath)

    private fun statsCacheFile(provider: String): File =
        File(v4LocalRoot, "cache_stats_${sanitizeKey(provider)}.json")

    fun loadCachedStatsJson(provider: String = activeProvider): JSONObject? {
        val f = statsCacheFile(provider)
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveCachedStatsJson(provider: String = activeProvider, obj: JSONObject) {
        runCatching {
            writeTextAtomically(statsCacheFile(provider), obj.toString())
        }
    }

    suspend fun migrateV3(
        steamAccountId: String,
        provider: String = activeProvider,
        progressFile: File? = null,
        pauseFlagFile: File? = null
    ): JSONObject = when {
        progressFile != null && pauseFlagFile != null -> runCmd(
            "v4-migrate-v3", provider, steamAccountId, deviceId, deviceName, "android",
            progressFile.absolutePath, pauseFlagFile.absolutePath
        )
        progressFile != null -> runCmd(
            "v4-migrate-v3", provider, steamAccountId, deviceId, deviceName, "android",
            progressFile.absolutePath
        )
        else -> runCmd("v4-migrate-v3", provider, steamAccountId, deviceId, deviceName, "android")
    }
}
