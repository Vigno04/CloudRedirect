package com.cloudredirect.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class SteamGameMeta(
    val appId: String,
    val name: String,
    val coverFile: File?
)

/**
 * Local disk + memory cache for Steam game titles and header cover images.
 * Instant offline load once cached; fetches missing entries lazily in the background.
 */
object SteamMetadataStore {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val titleCache = ConcurrentHashMap<String, String>()
    private val bitmapCache = ConcurrentHashMap<String, Bitmap>()
    @Volatile
    private var loadedFromDisk = false

    private fun metaFile(ctx: Context): File =
        File(File(ctx.filesDir, "v4_storage").apply { mkdirs() }, "steam_metadata_cache.json")

    private fun coverFile(ctx: Context, appId: String): File =
        File(File(ctx.filesDir, "v4_storage/covers").apply { mkdirs() }, "steam_$appId.jpg")

    @Synchronized
    private fun ensureLoaded(ctx: Context) {
        if (loadedFromDisk) return
        loadedFromDisk = true
        val f = metaFile(ctx)
        if (!f.isFile) return
        runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (v.isNotBlank()) titleCache[k] = v
            }
        }
    }

    @Synchronized
    private fun persistTitles(ctx: Context) {
        runCatching {
            val obj = JSONObject()
            for ((k, v) in titleCache) obj.put(k, v)
            val f = metaFile(ctx)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun getCachedTitle(ctx: Context, appId: String): String? {
        ensureLoaded(ctx)
        return titleCache[appId]
    }

    fun getCachedBitmap(ctx: Context, appId: String): Bitmap? {
        bitmapCache[appId]?.let { return it }
        val f = coverFile(ctx, appId)
        if (!f.isFile || f.length() < 512L) return null
        val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() ?: return null
        bitmapCache[appId] = bmp
        return bmp
    }

    suspend fun fetchIfMissing(ctx: Context, appId: String): SteamGameMeta = withContext(Dispatchers.IO) {
        ensureLoaded(ctx)
        var title = titleCache[appId]
        if (title.isNullOrBlank()) {
            title = fetchSteamTitle(appId)
            if (!title.isNullOrBlank()) {
                titleCache[appId] = title
                persistTitles(ctx)
            }
        }
        val cf = coverFile(ctx, appId)
        if (!cf.isFile || cf.length() < 512L) {
            downloadSteamCover(appId, cf)
        }
        if (cf.isFile && cf.length() >= 512L && !bitmapCache.containsKey(appId)) {
            runCatching { BitmapFactory.decodeFile(cf.absolutePath) }
                .getOrNull()
                ?.let { bitmapCache[appId] = it }
        }
        SteamGameMeta(
            appId = appId,
            name = title.orEmpty(),
            coverFile = if (cf.isFile && cf.length() >= 512L) cf else null
        )
    }

    private fun fetchSteamTitle(appId: String): String? {
        val url = "https://store.steampowered.com/api/appdetails?appids=$appId&filters=basic"
        return runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "CloudRedirect/4.0").build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val body = res.body?.string().orEmpty()
                val root = JSONObject(body)
                val appObj = root.optJSONObject(appId) ?: return@use null
                if (!appObj.optBoolean("success", false)) return@use null
                appObj.optJSONObject("data")?.optString("name")?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun downloadSteamCover(appId: String, dest: File): Boolean {
        val urls = listOf(
            "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/header.jpg",
            "https://cdn.cloudflare.steamstatic.com/steam/apps/$appId/header.jpg"
        )
        for (url in urls) {
            val ok = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "CloudRedirect/4.0").build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use false
                    val bytes = res.body?.bytes() ?: return@use false
                    if (bytes.size < 512) return@use false
                    val tmp = File(dest.parentFile, "${dest.name}.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                    true
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}
