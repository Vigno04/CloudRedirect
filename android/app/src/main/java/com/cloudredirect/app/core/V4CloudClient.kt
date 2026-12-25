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

        private const val STEAM_ID64_BASE = 76561197960265728L
        private val STEAM_ID64_RE = Regex("7656119\\d{10}")

        /**
         * Extracts a Steam3 account ID from a path containing a 64-bit SteamID
         * (e.g. `My Games/DRAGON QUEST.../Steam/76561198302610528` -> `"342344800"`).
         */
        internal fun extractSteamAccountIdFromSubPath(subPath: String?): String? {
            if (subPath.isNullOrBlank()) return null
            val match = STEAM_ID64_RE.find(subPath) ?: return null
            val id64 = match.value.toLongOrNull() ?: return null
            if (id64 <= STEAM_ID64_BASE) return null
            return (id64 - STEAM_ID64_BASE).toString()
        }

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

    private fun registryCacheFile(provider: String): File =
        File(v4LocalRoot, "cache_registry_${sanitizeKey(provider)}.json")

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

    fun loadCachedRegistryJson(provider: String = activeProvider): JSONObject? {
        val f = registryCacheFile(provider)
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveCachedRegistryJson(provider: String = activeProvider, obj: JSONObject) {
        runCatching {
            writeTextAtomically(registryCacheFile(provider), obj.toString())
        }
    }

    fun lastKnownAuthenticated(provider: String = activeProvider): Boolean =
        prefs.getBoolean("last_auth_ok_${sanitizeKey(provider)}", false)

    fun lastKnownFormatKind(provider: String = activeProvider): String =
        prefs.getString("last_format_kind_${sanitizeKey(provider)}", "").orEmpty()

    fun isAuthExpiredFlag(provider: String = activeProvider): Boolean =
        prefs.getBoolean("auth_expired_${sanitizeKey(provider)}", false)

    fun lastAuthError(provider: String = activeProvider): String =
        prefs.getString("last_auth_error_${sanitizeKey(provider)}", "").orEmpty()

    fun lastSyncedAtMs(provider: String = activeProvider): Long =
        prefs.getLong("last_synced_ms_${sanitizeKey(provider)}", 0L)

    private fun lastSyncedCnKey(provider: String, system: String, profile: String, gameId: String): String =
        "last_cn_${sanitizeKey(provider)}_${sanitizeKey(system)}_${sanitizeKey(profile)}_${sanitizeKey(gameId)}"

    fun getLastSyncedCn(
        system: String,
        profile: String,
        gameId: String,
        provider: String = activeProvider
    ): Long {
        if (profile.isBlank() || gameId.isBlank()) return 0L
        return prefs.getLong(lastSyncedCnKey(provider, system, profile, gameId), 0L)
    }

    fun setLastSyncedCn(
        system: String,
        profile: String,
        gameId: String,
        cn: Long,
        provider: String = activeProvider
    ) {
        if (profile.isBlank() || gameId.isBlank() || cn <= 0L) return
        prefs.edit().putLong(lastSyncedCnKey(provider, system, profile, gameId), cn).apply()
    }

    private fun resolveFallbackSteamProfile(gameId: String?, provider: String): String? {
        // 1. Prefer an exact cached game match if present
        val cachedGames = loadCachedGamesJson(provider)
        if (cachedGames != null) {
            val steamProfiles = linkedSetOf<String>()
            for (i in 0 until cachedGames.length()) {
                val o = cachedGames.optJSONObject(i) ?: continue
                if (!o.optString("system").equals("steam", ignoreCase = true)) continue
                val prof = o.optString("profile").trim()
                if (prof.isBlank()) continue
                if (!gameId.isNullOrBlank() && o.optString("game_id") == gameId) {
                    return prof
                }
                steamProfiles.add(prof)
            }
            if (steamProfiles.size == 1) return steamProfiles.first()
        }
        // 2. Fall back to a single Steam profile in cached registry.json
        val regProfiles = loadCachedRegistryJson(provider)?.optJSONObject("profiles")
        if (regProfiles != null) {
            val steamProfiles = linkedSetOf<String>()
            val keys = regProfiles.keys()
            while (keys.hasNext()) {
                val po = regProfiles.optJSONObject(keys.next()) ?: continue
                if (!po.optString("system").equals("steam", ignoreCase = true)) continue
                val pid = po.optString("profile_id").trim()
                if (pid.isNotBlank()) steamProfiles.add(pid)
            }
            if (steamProfiles.size == 1) return steamProfiles.first()
        }
        return null
    }

    fun saveConnectionSnapshot(provider: String = activeProvider, authenticated: Boolean, formatKind: String) {
        val k = sanitizeKey(provider)
        prefs.edit()
            .putBoolean("last_auth_ok_$k", authenticated)
            .putString("last_format_kind_$k", formatKind)
            .apply {
                if (authenticated) {
                    putBoolean("auth_expired_$k", false)
                    putString("last_auth_error_$k", "")
                    putLong("last_synced_ms_$k", System.currentTimeMillis())
                }
            }
            .apply()
    }

    fun markAuthExpired(reason: String, provider: String = activeProvider) {
        val k = sanitizeKey(provider)
        prefs.edit()
            .putBoolean("last_auth_ok_$k", false)
            .putBoolean("auth_expired_$k", true)
            .putString("last_auth_error_$k", reason.take(300))
            .apply()
    }

    fun clearAuthExpired(provider: String = activeProvider) {
        val k = sanitizeKey(provider)
        prefs.edit()
            .putBoolean("auth_expired_$k", false)
            .putString("last_auth_error_$k", "")
            .apply()
    }

    fun isNetworkConnected(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isAuthExpiredResult(json: JSONObject): Boolean {
        if (json.optBoolean("auth_expired", false)) return true
        val err = json.optString("error").lowercase()
        val authErr = json.optString("auth_error").lowercase()
        val combined = "$err $authErr"
        return combined.contains("auth_expired") ||
            combined.contains("invalid_grant") ||
            combined.contains("authentication expired") ||
            combined.contains("token has been expired") ||
            combined.contains("token expired") ||
            combined.contains("401 unauthorized") ||
            combined.contains("not authenticated")
    }

    data class ProfileResolution(
        val profileId: String? = null,
        val authExpired: Boolean = false,
        val networkError: Boolean = false,
        val error: String = ""
    )

    private fun lookupProfileInRegistryObj(reg: JSONObject?, system: String, localProfileId: String): String? {
        val profiles = reg?.optJSONObject("profiles") ?: return null
        val keys = profiles.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val p = profiles.optJSONObject(k) ?: continue
            if (!p.optString("system").equals(system, ignoreCase = true)) continue
            val map = p.optJSONObject("device_local_ids") ?: continue
            if (map.optString(deviceId) == localProfileId) {
                return p.optString("profile_id").ifBlank { null }
            }
        }
        return null
    }

    /**
     * Resolves an emulator's local profile ID to a cloud profile ID using the local cached
     * registry first (0 network calls, works offline / when OAuth expired), falling back to
     * the cloud registry only when not found locally.
     */
    suspend fun resolveCloudProfileOfflineFirst(
        system: String,
        localProfileId: String,
        subPath: String? = null,
        gameId: String? = null,
        provider: String = activeProvider
    ): ProfileResolution {
        if (system.equals("steam", ignoreCase = true)) {
            val resolved = localProfileId.ifBlank {
                extractSteamAccountIdFromSubPath(subPath)
                    ?: resolveFallbackSteamProfile(gameId, provider)
            }
            return ProfileResolution(profileId = resolved)
        }
        if (localProfileId.isBlank()) return ProfileResolution()

        // 1. Instant offline lookup in cached registry.json
        lookupProfileInRegistryObj(loadCachedRegistryJson(provider), system, localProfileId)?.let {
            return ProfileResolution(profileId = it)
        }

        // 2. Not in local cache -> try cloud registry if network available
        if (!isNetworkConnected()) {
            return ProfileResolution(networkError = true, error = "Device is offline")
        }
        val regRes = getRegistry(provider)
        if (isAuthExpiredResult(regRes)) {
            val err = regRes.optString("auth_error").ifBlank { regRes.optString("error", "Authentication expired") }
            return ProfileResolution(authExpired = true, error = err)
        }
        val regObj = regRes.optJSONObject("registry")
        if (regObj != null) {
            saveCachedRegistryJson(provider, regObj)
            return ProfileResolution(profileId = lookupProfileInRegistryObj(regObj, system, localProfileId))
        }
        if (!regRes.optBoolean("success", false)) {
            val err = regRes.optString("error")
            // "Registry not found" on a fresh cloud means unmapped; anything else is a reachability error
            val isUnreachable = !err.contains("Registry not found", ignoreCase = true)
            return ProfileResolution(networkError = isUnreachable, error = err)
        }
        return ProfileResolution()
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

    suspend fun bootstrap(provider: String = activeProvider): JSONObject =
        runCmd("v4-bootstrap", provider)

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
