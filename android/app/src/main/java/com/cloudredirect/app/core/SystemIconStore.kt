package com.cloudredirect.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Resolves canonical display names and caches official system logos on-demand from
 * Dashboard Icons (https://dashboardicons.com/icons) for known platforms.
 * Non-official / custom systems return null so the UI renders a generic gamepad icon.
 */
object SystemIconStore {
    private const val CDN_BASE = "https://cdn.jsdelivr.net/gh/homarr-labs/dashboard-icons/png/"

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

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
        val dir = File(ctx.cacheDir, "system_icons").apply { mkdirs() }
        return File(dir, "$slug.png")
    }

    fun getCachedIcon(ctx: Context, system: String): Bitmap? {
        val slug = dashboardIconSlug(system) ?: return null
        val f = cacheFile(ctx, slug)
        if (!f.isFile) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    suspend fun fetchIconIfMissing(ctx: Context, system: String): Bitmap? = withContext(Dispatchers.IO) {
        val slug = dashboardIconSlug(system) ?: return@withContext null
        val f = cacheFile(ctx, slug)
        if (f.isFile) {
            return@withContext runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
        }
        runCatching {
            val req = Request.Builder().url("$CDN_BASE$slug.png").build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                f.writeBytes(bytes)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }.getOrNull()
    }
}
