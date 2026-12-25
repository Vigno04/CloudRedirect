package com.cloudredirect.app.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class PendingUploadItem(
    val id: String,
    val system: String,
    val localProfileId: String,
    val cloudProfile: String,
    val gameId: String,
    val source: String,
    val queuedAt: Long,
    val updatedAt: Long,
    val attempts: Int,
    val lastError: String,
    val authError: Boolean,
    val guardrailTriggered: Boolean,
    val deferredWifi: Boolean,
    val fileCount: Int,
    val totalBytes: Long,
    val sessionStartTs: Long = 0L,
    val sessionEndTs: Long = 0L,
    val baseCloudCn: Long = 0L,
    val launchedOffline: Boolean = false,
    val conflictDetected: Boolean = false,
    val conflictCloudCn: Long = 0L,
    val conflictCloudUpdatedAt: Long = 0L,
    val conflictCloudDeviceName: String = "",
    val conflictCloudFileCount: Int = 0
) {
    val needsUserResolution: Boolean get() = conflictDetected || guardrailTriggered
}

/**
 * Durable on-device outbox for saves that could not be uploaded yet (offline, expired OAuth
 * session, Wi-Fi-only deferral, server error, or guardrail conflict).
 *
 * Stored in `filesDir/v4_storage/pending_uploads/` (never `cacheDir`) so Android cannot evict
 * queued saves before they reach the cloud.
 */
object PendingUploadStore {

    private val SAFE_RE = Regex("[^A-Za-z0-9._-]")

    internal fun safeSegment(raw: String): String =
        raw.trim().replace(SAFE_RE, "_").trim('.').ifBlank { "default" }.take(64)

    internal fun entryId(system: String, cloudProfile: String, localProfileId: String, gameId: String): String {
        val profKey = cloudProfile.ifBlank { "local_${localProfileId.ifBlank { "default" }}" }
        return "${safeSegment(system.lowercase())}__${safeSegment(profKey)}__${safeSegment(gameId)}"
    }

    internal fun rootDirFor(baseRoot: File): File = File(baseRoot, "pending_uploads").apply { mkdirs() }

    private fun rootDir(ctx: Context): File =
        rootDirFor(File(ctx.applicationContext.filesDir, "v4_storage"))

    fun getFilesDir(ctx: Context, item: PendingUploadItem): File =
        File(File(rootDir(ctx), item.id), "files")

    fun getGseFile(ctx: Context, item: PendingUploadItem): File? {
        val f = File(File(rootDir(ctx), item.id), "gse_achievements.json")
        return if (f.isFile) f else null
    }

    @Synchronized
    fun enqueueFromDir(
        ctx: Context,
        system: String,
        localProfileId: String,
        cloudProfile: String,
        gameId: String,
        source: String,
        saveDir: File,
        gseFile: File? = null,
        lastError: String = "",
        authError: Boolean = false,
        guardrailTriggered: Boolean = false,
        deferredWifi: Boolean = false,
        sessionStartTs: Long = 0L,
        sessionEndTs: Long = 0L,
        baseCloudCn: Long = 0L,
        launchedOffline: Boolean = false
    ): PendingUploadItem? = enqueueFromDirInRoot(
        baseRoot = File(ctx.applicationContext.filesDir, "v4_storage"),
        system = system,
        localProfileId = localProfileId,
        cloudProfile = cloudProfile,
        gameId = gameId,
        source = source,
        saveDir = saveDir,
        gseFile = gseFile,
        lastError = lastError,
        authError = authError,
        guardrailTriggered = guardrailTriggered,
        deferredWifi = deferredWifi,
        sessionStartTs = sessionStartTs,
        sessionEndTs = sessionEndTs,
        baseCloudCn = baseCloudCn,
        launchedOffline = launchedOffline
    )

    @Synchronized
    internal fun enqueueFromDirInRoot(
        baseRoot: File,
        system: String,
        localProfileId: String,
        cloudProfile: String,
        gameId: String,
        source: String,
        saveDir: File,
        gseFile: File? = null,
        lastError: String = "",
        authError: Boolean = false,
        guardrailTriggered: Boolean = false,
        deferredWifi: Boolean = false,
        sessionStartTs: Long = 0L,
        sessionEndTs: Long = 0L,
        baseCloudCn: Long = 0L,
        launchedOffline: Boolean = false
    ): PendingUploadItem? {
        if (!saveDir.isDirectory) return null
        val normSys = system.trim().lowercase()
        val id = entryId(normSys, cloudProfile, localProfileId, gameId)
        val entryDir = File(rootDirFor(baseRoot), id)
        entryDir.mkdirs()

        val tempFilesDir = File(entryDir, "files.tmp.${UUID.randomUUID().toString().take(8)}")
        tempFilesDir.mkdirs()

        var fileCount = 0
        var totalBytes = 0L
        try {
            val srcCanon = saveDir.canonicalPath
            saveDir.walkTopDown().filter { it.isFile }.forEach { src ->
                val rel = src.canonicalPath.removePrefix(srcCanon).trimStart(File.separatorChar)
                if (rel.isEmpty() || rel.startsWith(".cloudredirect") || rel.startsWith(".cr_staging")) return@forEach
                val dst = File(tempFilesDir, rel)
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
                fileCount++
                totalBytes += src.length()
            }
            if (fileCount == 0) {
                tempFilesDir.deleteRecursively()
                return null
            }

            val finalFilesDir = File(entryDir, "files")
            val oldBackupDir = File(entryDir, "files.old.${UUID.randomUUID().toString().take(8)}")
            if (finalFilesDir.exists()) {
                if (!finalFilesDir.renameTo(oldBackupDir)) {
                    finalFilesDir.deleteRecursively()
                }
            }
            if (!tempFilesDir.renameTo(finalFilesDir)) {
                tempFilesDir.copyRecursively(finalFilesDir, overwrite = true)
                tempFilesDir.deleteRecursively()
            }
            if (oldBackupDir.exists()) oldBackupDir.deleteRecursively()

            val dstGse = File(entryDir, "gse_achievements.json")
            if (gseFile != null && gseFile.isFile) {
                V4CloudClient.writeTextAtomically(dstGse, gseFile.readText(Charsets.UTF_8))
            }

            val now = System.currentTimeMillis() / 1000L
            val existing = readMeta(File(entryDir, "meta.json"))
            val mergedStart = if (sessionStartTs > 0L) {
                if (existing != null && existing.sessionStartTs > 0L) minOf(existing.sessionStartTs, sessionStartTs)
                else sessionStartTs
            } else {
                existing?.sessionStartTs ?: 0L
            }
            val mergedEnd = maxOf(sessionEndTs, existing?.sessionEndTs ?: 0L)

            val mergedBaseCn = when {
                existing != null && existing.baseCloudCn > 0L -> existing.baseCloudCn
                baseCloudCn > 0L -> baseCloudCn
                else -> 0L
            }
            val mergedLaunchedOffline = launchedOffline || (existing?.launchedOffline == true)

            val item = PendingUploadItem(
                id = id,
                system = normSys,
                localProfileId = localProfileId.ifBlank { existing?.localProfileId.orEmpty() },
                cloudProfile = cloudProfile.ifBlank { existing?.cloudProfile.orEmpty() },
                gameId = gameId,
                source = source.ifBlank { existing?.source ?: "unknown" },
                queuedAt = existing?.queuedAt ?: now,
                updatedAt = now,
                attempts = (existing?.attempts ?: 0) + 1,
                lastError = lastError.take(300),
                authError = authError,
                guardrailTriggered = guardrailTriggered,
                deferredWifi = deferredWifi,
                fileCount = fileCount,
                totalBytes = totalBytes,
                sessionStartTs = mergedStart,
                sessionEndTs = mergedEnd,
                baseCloudCn = mergedBaseCn,
                launchedOffline = mergedLaunchedOffline,
                // Reset conflictDetected so next reconnect compares against the freshest cloud HEAD
                conflictDetected = false,
                conflictCloudCn = 0L,
                conflictCloudUpdatedAt = 0L,
                conflictCloudDeviceName = "",
                conflictCloudFileCount = 0
            )
            writeMeta(File(entryDir, "meta.json"), item)
            return item
        } catch (t: Throwable) {
            tempFilesDir.deleteRecursively()
            throw t
        }
    }

    @Synchronized
    fun listAll(ctx: Context): List<PendingUploadItem> =
        listAllInRoot(File(ctx.applicationContext.filesDir, "v4_storage"))

    @Synchronized
    internal fun listAllInRoot(baseRoot: File): List<PendingUploadItem> {
        val root = File(baseRoot, "pending_uploads")
        if (!root.isDirectory) return emptyList()
        val out = mutableListOf<PendingUploadItem>()
        root.listFiles()?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            val metaFile = File(dir, "meta.json")
            val filesDir = File(dir, "files")
            if (!metaFile.isFile || !filesDir.isDirectory) return@forEach
            readMeta(metaFile)?.let { out.add(it) }
        }
        return out.sortedByDescending { it.updatedAt }
    }

    @Synchronized
    fun findForGame(
        ctx: Context,
        system: String,
        cloudProfile: String?,
        localProfileId: String?,
        gameId: String
    ): PendingUploadItem? = findForGameInRoot(
        File(ctx.applicationContext.filesDir, "v4_storage"),
        system,
        cloudProfile,
        localProfileId,
        gameId
    )

    @Synchronized
    internal fun findForGameInRoot(
        baseRoot: File,
        system: String,
        cloudProfile: String?,
        localProfileId: String?,
        gameId: String
    ): PendingUploadItem? {
        val normSys = system.trim().lowercase()
        return listAllInRoot(baseRoot).firstOrNull { item ->
            item.system == normSys &&
                item.gameId == gameId &&
                (
                    (!cloudProfile.isNullOrBlank() && item.cloudProfile == cloudProfile) ||
                        (!localProfileId.isNullOrBlank() && item.localProfileId == localProfileId) ||
                        (cloudProfile.isNullOrBlank() && localProfileId.isNullOrBlank())
                    )
        }
    }

    @Synchronized
    fun recordFailure(
        ctx: Context,
        item: PendingUploadItem,
        error: String,
        authError: Boolean,
        guardrailTriggered: Boolean = false,
        deferredWifi: Boolean = false
    ): PendingUploadItem {
        val entryDir = File(rootDir(ctx), item.id)
        val updated = item.copy(
            updatedAt = System.currentTimeMillis() / 1000L,
            attempts = item.attempts + 1,
            lastError = error.take(300),
            authError = authError,
            guardrailTriggered = guardrailTriggered,
            deferredWifi = deferredWifi
        )
        if (entryDir.isDirectory) {
            writeMeta(File(entryDir, "meta.json"), updated)
        }
        return updated
    }

    @Synchronized
    fun recordConflict(
        ctx: Context,
        item: PendingUploadItem,
        cloudCn: Long,
        cloudUpdatedAt: Long,
        cloudDeviceName: String,
        cloudFileCount: Int,
        summaryError: String
    ): PendingUploadItem = recordConflictInRoot(
        baseRoot = File(ctx.applicationContext.filesDir, "v4_storage"),
        item = item,
        cloudCn = cloudCn,
        cloudUpdatedAt = cloudUpdatedAt,
        cloudDeviceName = cloudDeviceName,
        cloudFileCount = cloudFileCount,
        summaryError = summaryError
    )

    @Synchronized
    internal fun recordConflictInRoot(
        baseRoot: File,
        item: PendingUploadItem,
        cloudCn: Long,
        cloudUpdatedAt: Long,
        cloudDeviceName: String,
        cloudFileCount: Int,
        summaryError: String
    ): PendingUploadItem {
        val entryDir = File(rootDirFor(baseRoot), item.id)
        val updated = item.copy(
            conflictDetected = true,
            conflictCloudCn = cloudCn,
            conflictCloudUpdatedAt = cloudUpdatedAt,
            conflictCloudDeviceName = cloudDeviceName.take(128),
            conflictCloudFileCount = cloudFileCount,
            lastError = summaryError.take(300),
            authError = false,
            deferredWifi = false
        )
        if (entryDir.isDirectory) {
            writeMeta(File(entryDir, "meta.json"), updated)
        }
        return updated
    }

    @Synchronized
    fun updateCloudProfile(ctx: Context, item: PendingUploadItem, resolvedProfile: String): PendingUploadItem {
        val entryDir = File(rootDir(ctx), item.id)
        val updated = item.copy(cloudProfile = resolvedProfile)
        if (entryDir.isDirectory) {
            writeMeta(File(entryDir, "meta.json"), updated)
        }
        return updated
    }

    @Synchronized
    fun remove(ctx: Context, item: PendingUploadItem) {
        removeInRoot(File(ctx.applicationContext.filesDir, "v4_storage"), item.id)
    }

    @Synchronized
    internal fun removeInRoot(baseRoot: File, itemId: String) {
        val dir = File(File(baseRoot, "pending_uploads"), itemId)
        if (dir.exists()) dir.deleteRecursively()
    }

    fun count(ctx: Context): Int = listAll(ctx).size

    private fun readMeta(metaFile: File): PendingUploadItem? {
        if (!metaFile.isFile) return null
        return runCatching {
            val o = JSONObject(metaFile.readText(Charsets.UTF_8))
            PendingUploadItem(
                id = o.optString("id"),
                system = o.optString("system"),
                localProfileId = o.optString("local_profile_id"),
                cloudProfile = o.optString("cloud_profile"),
                gameId = o.optString("game_id"),
                source = o.optString("source"),
                queuedAt = o.optLong("queued_at"),
                updatedAt = o.optLong("updated_at"),
                attempts = o.optInt("attempts", 1),
                lastError = o.optString("last_error"),
                authError = o.optBoolean("auth_error", false),
                guardrailTriggered = o.optBoolean("guardrail_triggered", false),
                deferredWifi = o.optBoolean("deferred_wifi", false),
                fileCount = o.optInt("file_count", 0),
                totalBytes = o.optLong("total_bytes", 0L),
                sessionStartTs = o.optLong("session_start_ts", 0L),
                sessionEndTs = o.optLong("session_end_ts", 0L),
                baseCloudCn = o.optLong("base_cloud_cn", 0L),
                launchedOffline = o.optBoolean("launched_offline", false),
                conflictDetected = o.optBoolean("conflict_detected", false),
                conflictCloudCn = o.optLong("conflict_cloud_cn", 0L),
                conflictCloudUpdatedAt = o.optLong("conflict_cloud_updated_at", 0L),
                conflictCloudDeviceName = o.optString("conflict_cloud_device_name"),
                conflictCloudFileCount = o.optInt("conflict_cloud_file_count", 0)
            ).takeIf { it.id.isNotBlank() && it.system.isNotBlank() && it.gameId.isNotBlank() }
        }.getOrNull()
    }

    private fun writeMeta(metaFile: File, item: PendingUploadItem) {
        val o = JSONObject().apply {
            put("id", item.id)
            put("system", item.system)
            put("local_profile_id", item.localProfileId)
            put("cloud_profile", item.cloudProfile)
            put("game_id", item.gameId)
            put("source", item.source)
            put("queued_at", item.queuedAt)
            put("updated_at", item.updatedAt)
            put("attempts", item.attempts)
            put("last_error", item.lastError)
            put("auth_error", item.authError)
            put("guardrail_triggered", item.guardrailTriggered)
            put("deferred_wifi", item.deferredWifi)
            put("file_count", item.fileCount)
            put("total_bytes", item.totalBytes)
            put("session_start_ts", item.sessionStartTs)
            put("session_end_ts", item.sessionEndTs)
            put("base_cloud_cn", item.baseCloudCn)
            put("launched_offline", item.launchedOffline)
            put("conflict_detected", item.conflictDetected)
            put("conflict_cloud_cn", item.conflictCloudCn)
            put("conflict_cloud_updated_at", item.conflictCloudUpdatedAt)
            put("conflict_cloud_device_name", item.conflictCloudDeviceName)
            put("conflict_cloud_file_count", item.conflictCloudFileCount)
        }
        V4CloudClient.writeTextAtomically(metaFile, o.toString(2), ownerOnly = true)
    }
}
