package com.cloudredirect.app.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.cloudredirect.nativecore.OkHttpCloudRedirectBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Handles Google Drive & OneDrive OAuth2 PKCE loopback login and R2/S3/WebDAV credential
 * configuration on Android, writing directly to filesDir/CloudRedirect/ where
 * libcloud_redirect_android.so reads them.
 */
class OAuthProviderService(
    private val context: Context,
    private val http: OkHttpClient = OkHttpCloudRedirectBridge.SHARED_CLIENT.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        private const val GDRIVE_CLIENT_ID =
            "1072944905499-vm2v2i5dvn0a0d2o4ca36i1vge8cvbn0.apps.googleusercontent.com"
        private const val GDRIVE_CLIENT_SECRET = "v6V3fKV_zWU7iw1DrpO1rknX"
        private const val GDRIVE_SCOPE_DEFAULT = "https://www.googleapis.com/auth/drive.file"
        private const val GDRIVE_SCOPE_CUSTOM = "https://www.googleapis.com/auth/drive"
        private const val GDRIVE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val GDRIVE_TOKEN_URL = "https://oauth2.googleapis.com/token"

        private const val ONEDRIVE_CLIENT_ID = "b15665d9-eda6-4092-8539-0eec376afd59"
        private const val ONEDRIVE_CLIENT_SECRET = "qtyfaBBYA403=unZUP40~_#"
        private const val ONEDRIVE_SCOPE = "Files.ReadWrite offline_access"
        private const val ONEDRIVE_AUTH_URL =
            "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
        private const val ONEDRIVE_TOKEN_URL =
            "https://login.microsoftonline.com/common/oauth2/v2.0/token"
        private const val ONEDRIVE_PORT = 53682

        internal fun htmlEscape(raw: String): String = buildString(raw.length) {
            for (ch in raw) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(ch)
                }
            }
        }
    }

    private val prefs = context.getSharedPreferences("cloudredirect_oauth", Context.MODE_PRIVATE)

    fun getCustomGDriveClientId(): String = prefs.getString("gdrive_client_id", "").orEmpty()
    fun getCustomGDriveClientSecret(): String = prefs.getString("gdrive_client_secret", "").orEmpty()

    fun saveCustomGDriveOAuth(clientId: String, clientSecret: String) {
        prefs.edit()
            .putString("gdrive_client_id", clientId.trim())
            .putString("gdrive_client_secret", clientSecret.trim())
            .apply()
    }

    /**
     * Returns true when no custom Google Drive OAuth client_id is configured, or when
     * the saved Google Drive token file was actually issued for the currently configured
     * custom client_id.
     */
    fun isGDriveTokenMatchingCustomKey(): Boolean {
        val expected = getCustomGDriveClientId().trim()
        if (expected.isEmpty()) return true
        val crDir = File(context.filesDir, "CloudRedirect")
        val configuredPath = runCatching {
            val cfgFile = File(crDir, "config.json")
            if (cfgFile.isFile) {
                JSONObject(cfgFile.readText(Charsets.UTF_8))
                    .optJSONObject("token_paths")
                    ?.optString("gdrive")
                    .orEmpty()
            } else ""
        }.getOrDefault("")
        val tokenFile = if (configuredPath.isNotBlank()) {
            File(configuredPath)
        } else {
            File(crDir, "tokens_gdrive.json")
        }
        if (!tokenFile.isFile) return false
        return try {
            val json = JSONObject(tokenFile.readText(Charsets.UTF_8))
            json.optString("refresh_token").isNotEmpty() &&
                json.optString("client_id").trim() == expected
        } catch (_: Throwable) {
            false
        }
    }

    private fun effectiveGDriveClientId(): String =
        getCustomGDriveClientId().ifBlank { GDRIVE_CLIENT_ID }

    private fun effectiveGDriveClientSecret(): String =
        if (getCustomGDriveClientId().isNotBlank()) getCustomGDriveClientSecret() else GDRIVE_CLIENT_SECRET

    suspend fun authorizeOAuth(provider: String): Result<String> = withContext(Dispatchers.IO) {
        SyncKeepAliveService.hold(context, context.getString(com.cloudredirect.app.R.string.android_oauth_signing_in, provider.uppercase())) {
            runCatching {
                val lower = provider.lowercase()
                require(lower == "gdrive" || lower == "onedrive") {
                    context.getString(com.cloudredirect.app.R.string.android_oauth_unsupported)
                }

                val state = randomUrlSafe(24)
                val verifier = randomUrlSafe(48)
                val challengeBytes = MessageDigest.getInstance("SHA-256")
                    .digest(verifier.toByteArray(Charsets.US_ASCII))
                val challenge = Base64.encodeToString(
                    challengeBytes,
                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                )

                val port = if (lower == "onedrive") ONEDRIVE_PORT else 0
                val server = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))
                server.soTimeout = 180_000

                try {
                    val actualPort = server.localPort
                    val redirectUri = if (lower == "onedrive") {
                        "http://localhost:$actualPort/callback"
                    } else {
                        "http://127.0.0.1:$actualPort/callback"
                    }

                    val authUrl = if (lower == "onedrive") {
                        "$ONEDRIVE_AUTH_URL?client_id=${URLEncoder.encode(ONEDRIVE_CLIENT_ID, "UTF-8")}" +
                            "&redirect_uri=${URLEncoder.encode(redirectUri, "UTF-8")}" +
                            "&response_type=code&scope=${URLEncoder.encode(ONEDRIVE_SCOPE, "UTF-8")}" +
                            "&prompt=consent&state=${URLEncoder.encode(state, "UTF-8")}" +
                            "&code_challenge=$challenge&code_challenge_method=S256"
                    } else {
                        val cid = effectiveGDriveClientId()
                        val scope = if (getCustomGDriveClientId().isNotBlank()) GDRIVE_SCOPE_CUSTOM else GDRIVE_SCOPE_DEFAULT
                        "$GDRIVE_AUTH_URL?client_id=${URLEncoder.encode(cid, "UTF-8")}" +
                            "&redirect_uri=${URLEncoder.encode(redirectUri, "UTF-8")}" +
                            "&response_type=code&scope=${URLEncoder.encode(scope, "UTF-8")}" +
                            "&access_type=offline&prompt=consent&state=${URLEncoder.encode(state, "UTF-8")}" +
                            "&code_challenge=$challenge&code_challenge_method=S256"
                    }

                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)

                    val code = waitForCallback(server, state)
                        ?: throw IllegalStateException(
                            context.getString(com.cloudredirect.app.R.string.android_oauth_cancelled_or_expired)
                        )

                    val tokenJson = exchangeCode(lower, code, redirectUri, verifier)
                    saveCredentialsAndConfig(lower, "tokens_$lower.json", tokenJson)
                    context.getString(com.cloudredirect.app.R.string.android_oauth_login_completed, lower.uppercase())
                } finally {
                    runCatching { server.close() }
                }
            }
        }
    }

    data class R2Credentials(
        val accountId: String = "",
        val accessKeyId: String = "",
        val secretAccessKey: String = "",
        val bucket: String = "",
        val customEndpoint: String = ""
    )

    data class S3Credentials(
        val endpoint: String = "",
        val region: String = "us-east-1",
        val bucket: String = "",
        val accessKeyId: String = "",
        val secretAccessKey: String = "",
        val keyPrefix: String = ""
    )

    data class WebDavCredentials(
        val url: String = "",
        val username: String = "",
        val password: String = ""
    )

    private fun readCredJson(fileName: String): JSONObject? {
        val f = File(File(context.filesDir, "CloudRedirect"), fileName)
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun loadR2Credentials(): R2Credentials {
        val obj = readCredJson("r2_credentials.json") ?: return R2Credentials()
        return R2Credentials(
            accountId = obj.optString("account_id"),
            accessKeyId = obj.optString("access_key_id"),
            secretAccessKey = obj.optString("secret_access_key"),
            bucket = obj.optString("bucket"),
            customEndpoint = obj.optString("endpoint")
        )
    }

    fun loadS3Credentials(): S3Credentials {
        val obj = readCredJson("s3_credentials.json") ?: return S3Credentials()
        return S3Credentials(
            endpoint = obj.optString("endpoint"),
            region = obj.optString("region").ifBlank { "us-east-1" },
            bucket = obj.optString("bucket"),
            accessKeyId = obj.optString("access_key_id"),
            secretAccessKey = obj.optString("secret_access_key"),
            keyPrefix = obj.optString("key_prefix")
        )
    }

    fun loadWebDavCredentials(): WebDavCredentials {
        val obj = readCredJson("webdav_credentials.json") ?: return WebDavCredentials()
        return WebDavCredentials(
            url = obj.optString("url"),
            username = obj.optString("username"),
            password = obj.optString("password")
        )
    }

    fun saveR2Credentials(
        accountId: String,
        accessKeyId: String,
        secretAccessKey: String,
        bucket: String,
        customEndpoint: String = ""
    ) {
        val obj = JSONObject().apply {
            put("account_id", accountId.trim().lowercase())
            put("access_key_id", accessKeyId.trim())
            put("secret_access_key", secretAccessKey.trim())
            put("bucket", bucket.trim())
            if (customEndpoint.isNotBlank()) put("endpoint", customEndpoint.trim())
        }
        saveCredentialsAndConfig("r2", "r2_credentials.json", obj)
    }

    fun saveWebDavCredentials(url: String, username: String, password: String) {
        val obj = JSONObject().apply {
            put("url", url.trim())
            put("username", username.trim())
            put("password", password)
        }
        saveCredentialsAndConfig("webdav", "webdav_credentials.json", obj)
    }

    fun saveS3Credentials(
        endpoint: String,
        region: String,
        bucket: String,
        accessKeyId: String,
        secretAccessKey: String,
        keyPrefix: String = "",
        pathStyle: Boolean = true
    ) {
        val cleanEndpoint = endpoint.trim()
        val obj = JSONObject().apply {
            if (cleanEndpoint.isNotBlank()) put("endpoint", cleanEndpoint)
            if (region.isNotBlank()) put("region", region.trim())
            put("bucket", bucket.trim())
            put("access_key_id", accessKeyId.trim())
            put("secret_access_key", secretAccessKey.trim())
            if (keyPrefix.isNotBlank()) put("key_prefix", keyPrefix.trim())
            put("path_style", pathStyle)
            if (cleanEndpoint.startsWith("http://", ignoreCase = true)) {
                put("allow_insecure_http", true)
            }
        }
        saveCredentialsAndConfig("s3", "s3_credentials.json", obj)
    }

    private fun exchangeCode(
        provider: String,
        code: String,
        redirectUri: String,
        verifier: String
    ): JSONObject {
        val form = FormBody.Builder()
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("grant_type", "authorization_code")
            .add("code_verifier", verifier)
            .apply {
                if (provider == "onedrive") {
                    add("client_id", ONEDRIVE_CLIENT_ID)
                    add("client_secret", ONEDRIVE_CLIENT_SECRET)
                    add("scope", ONEDRIVE_SCOPE)
                } else {
                    add("client_id", effectiveGDriveClientId())
                    val csec = effectiveGDriveClientSecret()
                    if (csec.isNotBlank()) add("client_secret", csec)
                }
            }
            .build()

        val tokenUrl = if (provider == "onedrive") ONEDRIVE_TOKEN_URL else GDRIVE_TOKEN_URL
        val req = Request.Builder().url(tokenUrl).post(form).build()

        http.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IllegalStateException("Token exchange failed (HTTP ${res.code}): $body")
            }
            val parsed = JSONObject(body)
            val expiresIn = parsed.optLong("expires_in", 3600L)
            val expiresAt = (System.currentTimeMillis() / 1000L) + expiresIn
            return JSONObject().apply {
                put("access_token", parsed.optString("access_token"))
                put("refresh_token", parsed.optString("refresh_token"))
                put("expires_in", expiresIn)
                put("expires_at", expiresAt)
                put("token_type", parsed.optString("token_type", "Bearer"))
                if (provider == "gdrive" && getCustomGDriveClientId().isNotBlank()) {
                    put("client_id", getCustomGDriveClientId())
                    if (getCustomGDriveClientSecret().isNotBlank()) {
                        put("client_secret", getCustomGDriveClientSecret())
                    }
                }
            }
        }
    }

    private fun saveCredentialsAndConfig(provider: String, fileName: String, credJson: JSONObject) {
        val crDir = File(context.filesDir, "CloudRedirect").apply { mkdirs() }
        val tokenFile = File(crDir, fileName)
        V4CloudClient.writeTextAtomically(tokenFile, credJson.toString(2), ownerOnly = true)

        val configFile = File(crDir, "config.json")
        val cfg = if (configFile.exists()) {
            runCatching { JSONObject(configFile.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
        cfg.put("provider", provider)
        val tokenPaths = cfg.optJSONObject("token_paths") ?: JSONObject()
        tokenPaths.put(provider, tokenFile.absolutePath)
        cfg.put("token_paths", tokenPaths)
        V4CloudClient.writeTextAtomically(configFile, cfg.toString(2), ownerOnly = true)
    }

    private fun waitForCallback(server: ServerSocket, expectedState: String): String? {
        val deadlineMs = System.currentTimeMillis() + 180_000L
        while (System.currentTimeMillis() < deadlineMs) {
            val remaining = (deadlineMs - System.currentTimeMillis()).toInt().coerceAtLeast(1000)
            server.soTimeout = remaining
            server.accept().use { sock ->
                sock.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val reqLine = reader.readLine() ?: return@use
                val parts = reqLine.split(" ")
                if (parts.size < 2 || parts[0] != "GET") {
                    val out = sock.getOutputStream()
                    out.write("HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return@use
                }
                val path = parts[1]
                if (!path.startsWith("/callback")) {
                    val out = sock.getOutputStream()
                    out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return@use
                }
                val query = path.substringAfter("?", "")
                val params = query.split("&").mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null
                    else runCatching {
                        URLDecoder.decode(part.substring(0, idx), "UTF-8") to
                            URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                    }.getOrNull()
                }.toMap()

                val stateOk = params["state"] == expectedState
                val okTitle = htmlEscape(context.getString(com.cloudredirect.app.R.string.android_oauth_callback_ok_title))
                val okBody = htmlEscape(context.getString(com.cloudredirect.app.R.string.android_oauth_callback_ok_body))
                val failTitle = htmlEscape(context.getString(com.cloudredirect.app.R.string.android_oauth_callback_fail_title))

                // Ignore stale/stray requests with mismatched state without aborting the active OAuth session.
                if (!stateOk) {
                    val html = "<html><body style='font-family:sans-serif;background:#121212;color:#fff;text-align:center;padding:48px'><h2>$failTitle</h2><p>state_mismatch</p></body></html>"
                    val bytes = html.toByteArray(Charsets.UTF_8)
                    val out = sock.getOutputStream()
                    out.write(("HTTP/1.1 400 Bad Request\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(bytes)
                    out.flush()
                    return@use
                }

                val code = params["code"]
                val safeErr = htmlEscape(params["error"] ?: "authorization_failed")
                val html = if (!code.isNullOrEmpty()) {
                    "<html><body style='font-family:sans-serif;background:#121212;color:#fff;text-align:center;padding:48px'><h2>$okTitle</h2><p>$okBody</p></body></html>"
                } else {
                    "<html><body style='font-family:sans-serif;background:#121212;color:#fff;text-align:center;padding:48px'><h2>$failTitle</h2><p>$safeErr</p></body></html>"
                }
                val bytes = html.toByteArray(Charsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray()
                )
                out.write(bytes)
                out.flush()
                return code
            }
        }
        return null
    }

    private fun randomUrlSafe(len: Int): String {
        val bytes = ByteArray(len).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            .take(len)
    }
}
