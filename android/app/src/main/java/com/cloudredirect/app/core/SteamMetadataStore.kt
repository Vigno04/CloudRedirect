package com.cloudredirect.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.cloudredirect.nativecore.OkHttpCloudRedirectBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class SteamGameMeta(
    val appId: String,
    val name: String,
    val coverFile: File?
)

/**
 * Local disk + bounded LRU memory cache for Steam game titles and header cover images.
 * Uses Steam's IStoreBrowseService/GetItems/v1 (same as Windows/Linux) so newer games
 * with hashed CDN paths load reliably.
 */
object SteamMetadataStore {

    private val SAFE_APP_ID_RE = Regex("^[0-9]{1,12}$")

    private val http: OkHttpClient by lazy {
        OkHttpCloudRedirectBridge.SHARED_CLIENT.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val titleCache = ConcurrentHashMap<String, String>()
    private val headerUrlCache = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<SteamGameMeta>>()

    // Bounded 24 MB memory cache for cover bitmaps so large libraries never OOM.
    private val bitmapCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    @Volatile
    private var loadedFromDisk = false

    private fun metaFile(ctx: Context): File =
        File(File(ctx.applicationContext.filesDir, "v4_storage").apply { mkdirs() }, "steam_metadata_cache.json")

    private fun coverFile(ctx: Context, appId: String): File =
        File(File(ctx.applicationContext.filesDir, "v4_storage/covers").apply { mkdirs() }, "steam_$appId.jpg")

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
            V4CloudClient.writeTextAtomically(metaFile(ctx), obj.toString())
        }
    }

    fun getCachedTitle(ctx: Context, appId: String): String? {
        if (!SAFE_APP_ID_RE.matches(appId)) return null
        ensureLoaded(ctx)
        return titleCache[appId]
    }

    fun getMemoryBitmap(appId: String): Bitmap? = bitmapCache.get(appId)

    suspend fun getCachedBitmap(ctx: Context, appId: String): Bitmap? {
        if (!SAFE_APP_ID_RE.matches(appId)) return null
        bitmapCache.get(appId)?.let { return it }
        return withContext(Dispatchers.IO) {
            bitmapCache.get(appId)?.let { return@withContext it }
            val f = coverFile(ctx, appId)
            if (!f.isFile || f.length() < 512L) return@withContext null
            val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() ?: return@withContext null
            bitmapCache.put(appId, bmp)
            bmp
        }
    }

    suspend fun fetchIfMissing(ctx: Context, appId: String): SteamGameMeta {
        if (!SAFE_APP_ID_RE.matches(appId)) {
            return SteamGameMeta(appId = appId, name = "", coverFile = null)
        }
        val existing = inFlight[appId]
        if (existing != null) return existing.await()

        val deferred = CompletableDeferred<SteamGameMeta>()
        val prev = inFlight.putIfAbsent(appId, deferred)
        if (prev != null) return prev.await()

        return try {
            val meta = fetchIfMissingInternal(ctx.applicationContext, appId)
            deferred.complete(meta)
            meta
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            SteamGameMeta(appId = appId, name = titleCache[appId].orEmpty(), coverFile = null)
        } finally {
            inFlight.remove(appId, deferred)
        }
    }

    private suspend fun fetchIfMissingInternal(ctx: Context, appId: String): SteamGameMeta = withContext(Dispatchers.IO) {
        ensureLoaded(ctx)
        var title = titleCache[appId]
        val cf = coverFile(ctx, appId)
        val needsCover = !cf.isFile || cf.length() < 512L
        var headerUrl = headerUrlCache[appId]

        if (title.isNullOrBlank() || (needsCover && headerUrl.isNullOrBlank())) {
            val fetched = fetchFromStoreBrowse(appId) ?: fetchFromAppDetails(appId)
            if (fetched != null) {
                if (title.isNullOrBlank() && fetched.first.isNotBlank()) {
                    title = fetched.first
                    titleCache[appId] = title
                    persistTitles(ctx)
                }
                val resolvedUrl = fetched.second
                if (!resolvedUrl.isNullOrBlank()) {
                    headerUrl = resolvedUrl
                    headerUrlCache[appId] = resolvedUrl
                }
            }
        }

        if (needsCover) {
            downloadSteamCover(appId, headerUrl, cf)
        }
        if (cf.isFile && cf.length() >= 512L && bitmapCache.get(appId) == null) {
            runCatching { BitmapFactory.decodeFile(cf.absolutePath) }
                .getOrNull()
                ?.let { bitmapCache.put(appId, it) }
        }
        SteamGameMeta(
            appId = appId,
            name = title.orEmpty(),
            coverFile = if (cf.isFile && cf.length() >= 512L) cf else null
        )
    }

    private fun fetchFromStoreBrowse(appId: String): Pair<String, String?>? {
        val numericId = appId.toLongOrNull() ?: return null
        return runCatching {
            val reqObj = JSONObject().apply {
                put("ids", JSONArray().put(JSONObject().put("appid", numericId)))
                put("context", JSONObject().apply {
                    put("language", "english")
                    put("country_code", "US")
                })
                put("data_request", JSONObject().apply {
                    put("include_basic_info", true)
                    put("include_assets", true)
                })
            }
            val encoded = URLEncoder.encode(reqObj.toString(), "UTF-8")
            val url = "https://api.steampowered.com/IStoreBrowseService/GetItems/v1?input_json=$encoded"
            val req = Request.Builder().url(url).header("User-Agent", "CloudRedirect/4.0").build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val body = res.body?.string().orEmpty()
                val items = JSONObject(body)
                    .optJSONObject("response")
                    ?.optJSONArray("store_items") ?: return@use null
                if (items.length() == 0) return@use null
                val item = items.getJSONObject(0)
                val name = item.optString("name").orEmpty()
                val assets = item.optJSONObject("assets")
                val header = assets?.optString("header").orEmpty()
                val headerUrl = if (header.isNotBlank()) {
                    "https://shared.steamstatic.com/store_item_assets/steam/apps/$appId/$header"
                } else null
                if (name.isBlank() && headerUrl == null) null else Pair(name, headerUrl)
            }
        }.getOrNull()
    }

    private fun fetchFromAppDetails(appId: String): Pair<String, String?>? {
        val url = "https://store.steampowered.com/api/appdetails?appids=$appId&filters=basic"
        return runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "CloudRedirect/4.0").build()
            http.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val body = res.body?.string().orEmpty()
                val appObj = JSONObject(body).optJSONObject(appId) ?: return@use null
                if (!appObj.optBoolean("success", false)) return@use null
                val data = appObj.optJSONObject("data") ?: return@use null
                val name = data.optString("name").orEmpty()
                val headerUrl = data.optString("header_image").takeIf { it.startsWith("https://") }
                if (name.isBlank() && headerUrl == null) null else Pair(name, headerUrl)
            }
        }.getOrNull()
    }

    private fun downloadSteamCover(appId: String, resolvedHeaderUrl: String?, dest: File): Boolean {
        val urls = buildList {
            if (!resolvedHeaderUrl.isNullOrBlank()) add(resolvedHeaderUrl)
            add("https://shared.steamstatic.com/store_item_assets/steam/apps/$appId/header.jpg")
            add("https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/header.jpg")
            add("https://cdn.cloudflare.steamstatic.com/steam/apps/$appId/header.jpg")
        }.distinct()

        for (url in urls) {
            val ok = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "CloudRedirect/4.0").build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use false
                    val bytes = res.body?.bytes() ?: return@use false
                    if (bytes.size < 512) return@use false
                    val tmp = File(dest.parentFile, "${dest.name}.${UUID.randomUUID().toString().take(8)}.tmp")
                    try {
                        tmp.writeBytes(bytes)
                        if (!tmp.renameTo(dest)) {
                            tmp.copyTo(dest, overwrite = true)
                            tmp.delete()
                        }
                    } finally {
                        if (tmp.exists()) tmp.delete()
                    }
                    true
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}
