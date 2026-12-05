package com.cloudredirect.nativecore

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class CloudRedirectHttpResponse(
    @JvmField val status: Int,
    @JvmField val body: ByteArray,
    @JvmField val location: String,
    @JvmField val headers: Array<String>,
    @JvmField val tlsFailure: Boolean = false
)

interface CloudRedirectHttpBridge {
    fun execute(
        method: String,
        url: String,
        body: ByteArray?,
        headers: Array<String>,
        followRedirects: Boolean,
        allowInsecureTls: Boolean,
        timeoutSec: Int
    ): CloudRedirectHttpResponse
}

class OkHttpCloudRedirectBridge(
    private val baseClient: OkHttpClient = SHARED_CLIENT
) : CloudRedirectHttpBridge {

    companion object {
        /** Last transport-level failure (exception class + message); surfaced in the UI. */
        @Volatile
        var lastFailure: String = ""

        // One process-wide client: keeps TLS/HTTP2 connections to Google alive across the
        // many small Drive API calls the native core issues (avoids a handshake per call).
        val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES))
                .dispatcher(okhttp3.Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 16
                })
                .retryOnConnectionFailure(true)
                .build()
        }

        // Trust-all client is expensive to build; build once and derive from it.
        private val INSECURE_CLIENT: OkHttpClient by lazy {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
            }
            SHARED_CLIENT.newBuilder()
                .sslSocketFactory(ssl.socketFactory, trustAll)
                .hostnameVerifier { _, _ -> true }
                .build()
        }
    }

    override fun execute(
        method: String,
        url: String,
        body: ByteArray?,
        headers: Array<String>,
        followRedirects: Boolean,
        allowInsecureTls: Boolean,
        timeoutSec: Int
    ): CloudRedirectHttpResponse {
        val builder = (if (allowInsecureTls) INSECURE_CLIENT else baseClient).newBuilder()
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .connectTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .writeTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)

        val reqBuilder = Request.Builder().url(url)
        var contentType: String? = null
        for (line in headers) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            if (name.equals("Content-Type", ignoreCase = true)) {
                contentType = value
            }
            reqBuilder.addHeader(name, value)
        }

        val upperMethod = method.uppercase()
        val reqBody = when {
            upperMethod == "GET" || upperMethod == "HEAD" -> null
            body != null -> body.toRequestBody(contentType?.toMediaTypeOrNull())
            upperMethod == "POST" || upperMethod == "PUT" || upperMethod == "PATCH" ->
                ByteArray(0).toRequestBody(contentType?.toMediaTypeOrNull())
            else -> null
        }
        reqBuilder.method(upperMethod, reqBody)

        val t0 = android.os.SystemClock.elapsedRealtime()
        return try {
            builder.build().newCall(reqBuilder.build()).execute().use { res ->
                val respBytes = res.body?.bytes() ?: ByteArray(0)
                val loc = res.header("Location") ?: ""
                val flatHeaders = ArrayList<String>(res.headers.size * 2)
                for (i in 0 until res.headers.size) {
                    flatHeaders.add(res.headers.name(i))
                    flatHeaders.add(res.headers.value(i))
                }
                android.util.Log.d("CRHttp", "$upperMethod ${url.substringBefore('?').takeLast(70)} -> ${res.code} ${android.os.SystemClock.elapsedRealtime() - t0}ms ${respBytes.size}B")
                CloudRedirectHttpResponse(
                    status = res.code,
                    body = respBytes,
                    location = loc,
                    headers = flatHeaders.toTypedArray()
                )
            }
        } catch (e: Exception) {
            // Native code reports every status==0 as "Timeout"; keep the real cause visible.
            lastFailure = "${e.javaClass.simpleName}: ${e.message}"
            android.util.Log.w(
                "CRHttp",
                "$upperMethod ${url.substringBefore('?').takeLast(70)} FAILED after " +
                    "${android.os.SystemClock.elapsedRealtime() - t0}ms: ${e.javaClass.simpleName}: ${e.message}"
            )
            val isTls = e is javax.net.ssl.SSLException ||
                e is javax.net.ssl.SSLHandshakeException ||
                e is java.security.cert.CertificateException ||
                (e.cause is javax.net.ssl.SSLException) ||
                (e.cause is java.security.cert.CertificateException)
            CloudRedirectHttpResponse(0, ByteArray(0), "", emptyArray(), isTls)
        }
    }
}

object CloudRedirectNative {
    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("cloud_redirect_android")
            isLoaded = true
        } catch (_: UnsatisfiedLinkError) {
            isLoaded = false
        }
    }

    @JvmStatic
    external fun nativeInit(configDir: String, httpBridge: CloudRedirectHttpBridge): Boolean

    @JvmStatic
    external fun nativeGetVersion(): String

    @JvmStatic
    external fun nativeRunCommand(command: String, args: Array<String>): String
}
