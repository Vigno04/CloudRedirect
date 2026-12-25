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
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Resolves canonical display names and caches official system logos on-demand from
 * Dashboard Icons (https://dashboardicons.com/icons) for known platforms.
 * Non-official / custom systems return null so the UI renders a generic gamepad icon.
 */
object SystemIconStore {
    private const val CDN_BASE = "https://cdn.jsdelivr.net/gh/homarr-labs/dashboard-icons/png/"

    private val http: OkHttpClient by lazy {
        OkHttpCloudRedirectBridge.SHARED_CLIENT.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val memoryCache = object : LruCache<String, Bitmap>(4 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()

    fun displayName(system: String): String = when (system.lowercase()) {
        "steam" -> "Steam"
        "switch" -> "Nintendo Switch"
        "switch2" -> "Nintendo Switch 2"
        "ps1" -> "PlayStation"
        "ps2" -> "PlayStation 2"
        "ps3" -> "PlayStation 3"
        "psp" -> "PSP"
        "psvita" -> "PS Vita"
        "gc" -> "GameCube"
        "wii" -> "Wii"
        "wiiu" -> "Wii U"
        "3ds" -> "Nintendo 3DS"
        "nds" -> "Nintendo DS"
        "gba" -> "Game Boy Advance"
        "gbc" -> "Game Boy Color"
        "gb" -> "Game Boy"
        "n64" -> "Nintendo 64"
        "snes" -> "SNES"
        "nes" -> "NES"
        "xbox" -> "Xbox"
        "xbox360" -> "Xbox 360"
        "android" -> "Android"
        "pc" -> "PC"
        else -> system.replaceFirstChar { it.uppercase() }
    }

    fun dashboardIconSlug(system: String): String? = when (system.lowercase()) {
        "steam" -> "steam"
        "ps1", "ps2", "ps3", "psp", "psvita" -> "playstation"
        "switch", "switch2" -> "nintendo-switch"
        "gc", "wii" -> "dolphin"
        "xbox", "xbox360" -> "xbox"
        "android" -> "android"
        else -> null
    }

    private fun cacheFile(ctx: Context, slug: String): File {
        val dir = File(ctx.applicationContext.cacheDir, "system_icons").apply { mkdirs() }
        return File(dir, "$slug.png")
    }

    fun getMemoryIcon(system: String): Bitmap? {
        val slug = dashboardIconSlug(system) ?: return null
        return memoryCache.get(slug)
    }

    suspend fun fetchIconIfMissing(ctx: Context, system: String): Bitmap? {
        val slug = dashboardIconSlug(system) ?: return null
        memoryCache.get(slug)?.let { return it }

        val existing = inFlight[slug]
        if (existing != null) return existing.await()

        val deferred = CompletableDeferred<Bitmap?>()
        val prev = inFlight.putIfAbsent(slug, deferred)
        if (prev != null) return prev.await()

        return try {
            val bmp = withContext(Dispatchers.IO) {
                val f = cacheFile(ctx, slug)
                if (f.isFile) {
                    val decoded = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
                    if (decoded != null) {
                        memoryCache.put(slug, decoded)
                        return@withContext decoded
                    }
                }
                runCatching {
                    val req = Request.Builder().url("$CDN_BASE$slug.png").build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val bytes = resp.body?.bytes() ?: return@use null
                        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                        val tmp = File(f.parentFile, "${f.name}.${UUID.randomUUID().toString().take(8)}.tmp")
                        try {
                            tmp.writeBytes(bytes)
                            if (!tmp.renameTo(f)) {
                                tmp.copyTo(f, overwrite = true)
                                tmp.delete()
                            }
                        } finally {
                            if (tmp.exists()) tmp.delete()
                        }
                        memoryCache.put(slug, decoded)
                        decoded
                    }
                }.getOrNull()
            }
            deferred.complete(bmp)
            bmp
        } catch (t: Throwable) {
            deferred.complete(null)
            null
        } finally {
            inFlight.remove(slug, deferred)
        }
    }
}
