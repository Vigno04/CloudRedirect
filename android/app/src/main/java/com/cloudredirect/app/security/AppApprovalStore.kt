package com.cloudredirect.app.security

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.cloudredirect.app.core.V4CloudClient
import com.cloudredirect.app.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ApprovedApp(
    val packageName: String,
    val appLabel: String,
    val certSha256: String,
    val allowedSystems: Set<String>, // e.g. setOf("steam", "switch") or setOf("*")
    val approvedAt: Long
)

data class PendingAppRequest(
    val packageName: String,
    val appLabel: String,
    val certSha256: String,
    val requestedSystem: String,
    val requestedAt: Long
)

data class BlockedApp(
    val packageName: String,
    val appLabel: String,
    val certSha256: String,
    val blockedAt: Long
)

/**
 * Controls which external apps (GameNative, Eden, future emulators) may access the
 * CloudRedirect ContentProvider bridge. Verifies caller identity by APK signing certificate
 * SHA-256 so unapproved or spoofed apps are always rejected.
 */
object AppApprovalStore {

    private const val CHANNEL_ID = "cloudredirect_alerts"
    const val NOTIF_APPROVAL_ID = 4001
    private const val NOTIF_APPROVAL_BASE = 4200
    private const val NOTIF_LIMBO_ID = 4002

    @Volatile
    private var cachedRoot: JSONObject? = null
    private val decisionLatches = ConcurrentHashMap<String, CopyOnWriteArrayList<CountDownLatch>>()
    private val profileLatches = ConcurrentHashMap<String, CopyOnWriteArrayList<CountDownLatch>>()

    private fun storeFile(ctx: Context): File = File(ctx.applicationContext.filesDir, "approved_apps.json")

    fun approvalNotificationIdFor(packageName: String): Int =
        NOTIF_APPROVAL_BASE + (packageName.hashCode() and 0x0FFF)

    fun waitForDecision(packageName: String, timeoutMs: Long) {
        val latch = CountDownLatch(1)
        val list = decisionLatches.computeIfAbsent(packageName) { CopyOnWriteArrayList() }
        list.add(latch)
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            list.remove(latch)
        }
    }

    private fun signalDecision(packageName: String) {
        decisionLatches[packageName]?.forEach { it.countDown() }
    }

    fun waitForProfileAssignment(system: String, localProfileId: String, timeoutMs: Long) {
        val key = "${system.lowercase()}/$localProfileId"
        val latch = CountDownLatch(1)
        val list = profileLatches.computeIfAbsent(key) { CopyOnWriteArrayList() }
        list.add(latch)
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            list.remove(latch)
        }
    }

    fun notifyProfileAssigned(system: String, localProfileId: String) {
        val key = "${system.lowercase()}/$localProfileId"
        profileLatches[key]?.forEach { it.countDown() }
    }

    fun resolveCallerCertSha256(ctx: Context, packageName: String): Pair<String, String>? {
        return runCatching {
            val pm = ctx.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val label = pm.getApplicationLabel(appInfo).toString()

            val sigList: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pkgInfo = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val info = pkgInfo.signingInfo ?: return null
                val sigs = if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
                sigs?.map { it.toByteArray() }?.filter { it.isNotEmpty() }.orEmpty()
            } else {
                @Suppress("DEPRECATION")
                val pkgInfo = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                pkgInfo.signatures?.map { it.toByteArray() }?.filter { it.isNotEmpty() }.orEmpty()
            }
            if (sigList.isEmpty()) return null

            val md = MessageDigest.getInstance("SHA-256")
            val hex = if (sigList.size == 1) {
                md.digest(sigList[0]).joinToString("") { "%02x".format(it) }
            } else {
                // Hash all signers deterministically when an APK carries multiple certificates.
                val perCert = sigList.map { cert ->
                    MessageDigest.getInstance("SHA-256").digest(cert)
                        .joinToString("") { "%02x".format(it) }
                }.sorted()
                md.digest(perCert.joinToString(":").toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            }
            label to hex
        }.getOrNull()
    }

    @Synchronized
    private fun readRoot(ctx: Context): JSONObject {
        cachedRoot?.let { return JSONObject(it.toString()) }
        val f = storeFile(ctx)
        val parsed = if (f.isFile) {
            runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }
        cachedRoot = parsed
        return JSONObject(parsed.toString())
    }

    @Synchronized
    private fun writeRoot(ctx: Context, root: JSONObject) {
        V4CloudClient.writeTextAtomically(storeFile(ctx), root.toString(2), ownerOnly = true)
        cachedRoot = JSONObject(root.toString())
    }

    fun listApproved(ctx: Context): List<ApprovedApp> {
        val arr = readRoot(ctx).optJSONArray("approved") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val systemsArr = o.optJSONArray("allowed_systems")
            val systems = mutableSetOf<String>()
            if (systemsArr != null) {
                for (j in 0 until systemsArr.length()) systems.add(systemsArr.optString(j))
            }
            ApprovedApp(
                packageName = o.optString("package_name"),
                appLabel = o.optString("app_label"),
                certSha256 = o.optString("cert_sha256"),
                allowedSystems = systems,
                approvedAt = o.optLong("approved_at")
            )
        }
    }

    fun listPending(ctx: Context): List<PendingAppRequest> {
        val arr = readRoot(ctx).optJSONArray("pending") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            PendingAppRequest(
                packageName = o.optString("package_name"),
                appLabel = o.optString("app_label"),
                certSha256 = o.optString("cert_sha256"),
                requestedSystem = o.optString("requested_system", "*"),
                requestedAt = o.optLong("requested_at")
            )
        }
    }

    fun listBlocked(ctx: Context): List<BlockedApp> {
        val arr = readRoot(ctx).optJSONArray("blocked") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            BlockedApp(
                packageName = o.optString("package_name"),
                appLabel = o.optString("app_label"),
                certSha256 = o.optString("cert_sha256"),
                blockedAt = o.optLong("blocked_at")
            )
        }
    }

    fun isCallerBlocked(ctx: Context, packageName: String): Boolean {
        return listBlocked(ctx).any { it.packageName == packageName }
    }

    fun isCallerApproved(ctx: Context, packageName: String, system: String): Boolean {
        if (packageName == ctx.packageName) return true
        if (isCallerBlocked(ctx, packageName)) return false
        val (_, certHex) = resolveCallerCertSha256(ctx, packageName) ?: return false
        val sysLower = system.lowercase()
        return listApproved(ctx).any { app ->
            app.packageName == packageName &&
                app.certSha256.equals(certHex, ignoreCase = true) &&
                (app.allowedSystems.contains("*") || app.allowedSystems.any { it.equals(sysLower, ignoreCase = true) })
        }
    }

    @Synchronized
    fun recordPendingRequest(ctx: Context, packageName: String, requestedSystem: String) {
        if (isCallerBlocked(ctx, packageName)) return
        val (label, certHex) = resolveCallerCertSha256(ctx, packageName) ?: return
        val root = readRoot(ctx)
        val pending = root.optJSONArray("pending") ?: JSONArray()
        var alreadyPending = false
        for (i in 0 until pending.length()) {
            val o = pending.optJSONObject(i) ?: continue
            if (o.optString("package_name") == packageName && o.optString("cert_sha256") == certHex) {
                alreadyPending = true
                break
            }
        }
        if (!alreadyPending) {
            pending.put(JSONObject().apply {
                put("package_name", packageName)
                put("app_label", label)
                put("cert_sha256", certHex)
                put("requested_system", requestedSystem)
                put("requested_at", System.currentTimeMillis() / 1000L)
            })
            root.put("pending", pending)
            writeRoot(ctx, root)
        }

        postApprovalNotification(ctx, packageName, label, certHex, requestedSystem)
    }

    @Synchronized
    fun approveApp(ctx: Context, req: PendingAppRequest, allowedSystems: Set<String> = setOf("*")) {
        val root = readRoot(ctx)
        val approved = root.optJSONArray("approved") ?: JSONArray()
        val filteredApproved = JSONArray()
        for (i in 0 until approved.length()) {
            val o = approved.optJSONObject(i) ?: continue
            if (o.optString("package_name") != req.packageName) filteredApproved.put(o)
        }
        filteredApproved.put(JSONObject().apply {
            put("package_name", req.packageName)
            put("app_label", req.appLabel)
            put("cert_sha256", req.certSha256)
            put("allowed_systems", JSONArray(allowedSystems.toList()))
            put("approved_at", System.currentTimeMillis() / 1000L)
        })
        root.put("approved", filteredApproved)

        val pending = root.optJSONArray("pending") ?: JSONArray()
        val remaining = JSONArray()
        for (i in 0 until pending.length()) {
            val o = pending.optJSONObject(i) ?: continue
            if (o.optString("package_name") != req.packageName) remaining.put(o)
        }
        root.put("pending", remaining)

        // Also remove from blocked list if it was previously blocked
        val blocked = root.optJSONArray("blocked") ?: JSONArray()
        val remainingBlocked = JSONArray()
        for (i in 0 until blocked.length()) {
            val o = blocked.optJSONObject(i) ?: continue
            if (o.optString("package_name") != req.packageName) remainingBlocked.put(o)
        }
        root.put("blocked", remainingBlocked)
        writeRoot(ctx, root)
        signalDecision(req.packageName)
    }

    @Synchronized
    fun blockApp(ctx: Context, packageName: String, appLabel: String, certSha256: String) {
        val root = readRoot(ctx)
        val pending = root.optJSONArray("pending") ?: JSONArray()
        val remPending = JSONArray()
        for (i in 0 until pending.length()) {
            val o = pending.optJSONObject(i) ?: continue
            if (o.optString("package_name") != packageName) remPending.put(o)
        }
        root.put("pending", remPending)

        val approved = root.optJSONArray("approved") ?: JSONArray()
        val remApproved = JSONArray()
        for (i in 0 until approved.length()) {
            val o = approved.optJSONObject(i) ?: continue
            if (o.optString("package_name") != packageName) remApproved.put(o)
        }
        root.put("approved", remApproved)

        val blocked = root.optJSONArray("blocked") ?: JSONArray()
        val filtBlocked = JSONArray()
        for (i in 0 until blocked.length()) {
            val o = blocked.optJSONObject(i) ?: continue
            if (o.optString("package_name") != packageName) filtBlocked.put(o)
        }
        filtBlocked.put(JSONObject().apply {
            put("package_name", packageName)
            put("app_label", appLabel.ifBlank { packageName })
            put("cert_sha256", certSha256)
            put("blocked_at", System.currentTimeMillis() / 1000L)
        })
        root.put("blocked", filtBlocked)
        writeRoot(ctx, root)
        signalDecision(packageName)
    }

    @Synchronized
    fun unblockApp(ctx: Context, packageName: String) {
        val root = readRoot(ctx)
        val blocked = root.optJSONArray("blocked") ?: return
        val remaining = JSONArray()
        for (i in 0 until blocked.length()) {
            val o = blocked.optJSONObject(i) ?: continue
            if (o.optString("package_name") != packageName) remaining.put(o)
        }
        root.put("blocked", remaining)
        writeRoot(ctx, root)
    }

    @Synchronized
    fun rejectPending(ctx: Context, packageName: String) {
        val root = readRoot(ctx)
        val pending = root.optJSONArray("pending") ?: return
        val remaining = JSONArray()
        for (i in 0 until pending.length()) {
            val o = pending.optJSONObject(i) ?: continue
            if (o.optString("package_name") != packageName) remaining.put(o)
        }
        root.put("pending", remaining)
        writeRoot(ctx, root)
        signalDecision(packageName)
    }

    @Synchronized
    fun revokeApproved(ctx: Context, packageName: String) {
        val root = readRoot(ctx)
        val approved = root.optJSONArray("approved") ?: return
        val remaining = JSONArray()
        for (i in 0 until approved.length()) {
            val o = approved.optJSONObject(i) ?: continue
            if (o.optString("package_name") != packageName) remaining.put(o)
        }
        root.put("approved", remaining)
        writeRoot(ctx, root)
    }

    fun notifyNewEmulatorProfile(ctx: Context, system: String, localProfileId: String, gameId: String) {
        val shortId = localProfileId.take(8)
        postAlertNotification(
            ctx,
            NOTIF_LIMBO_ID,
            ctx.getString(com.cloudredirect.app.R.string.android_limbo_notif_title, system.uppercase()),
            ctx.getString(com.cloudredirect.app.R.string.android_limbo_notif_body, shortId, gameId)
        )
    }

    private fun postApprovalNotification(
        ctx: Context,
        packageName: String,
        label: String,
        certHex: String,
        requestedSystem: String
    ) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(ctx, nm)

        val notifId = approvalNotificationIdFor(packageName)
        val baseReqCode = notifId * 3

        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "settings")
        }
        val openPi = PendingIntent.getActivity(
            ctx, baseReqCode, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val approveIntent = Intent(ctx, AppApprovalReceiver::class.java).apply {
            action = AppApprovalReceiver.ACTION_APPROVE
            putExtra(AppApprovalReceiver.EXTRA_PACKAGE, packageName)
            putExtra(AppApprovalReceiver.EXTRA_LABEL, label)
            putExtra(AppApprovalReceiver.EXTRA_CERT, certHex)
            putExtra(AppApprovalReceiver.EXTRA_NOTIF_ID, notifId)
        }
        val approvePi = PendingIntent.getBroadcast(
            ctx, baseReqCode + 1, approveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val blockIntent = Intent(ctx, AppApprovalReceiver::class.java).apply {
            action = AppApprovalReceiver.ACTION_BLOCK
            putExtra(AppApprovalReceiver.EXTRA_PACKAGE, packageName)
            putExtra(AppApprovalReceiver.EXTRA_LABEL, label)
            putExtra(AppApprovalReceiver.EXTRA_CERT, certHex)
            putExtra(AppApprovalReceiver.EXTRA_NOTIF_ID, notifId)
        }
        val blockPi = PendingIntent.getBroadcast(
            ctx, baseReqCode + 2, blockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val message = ctx.getString(com.cloudredirect.app.R.string.android_access_req_body, label, packageName, requestedSystem)
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(ctx.getString(com.cloudredirect.app.R.string.android_access_req_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(0, ctx.getString(com.cloudredirect.app.R.string.android_approve), approvePi)
            .addAction(0, ctx.getString(com.cloudredirect.app.R.string.android_block), blockPi)
            .build()
        runCatching { nm.notify(notifId, notif) }
    }

    private fun ensureChannel(ctx: Context, nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                ctx.getString(com.cloudredirect.app.R.string.android_security_channel),
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun postAlertNotification(ctx: Context, id: Int, title: String, message: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(ctx, nm)
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "settings")
        }
        val pi = PendingIntent.getActivity(
            ctx, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(id, notif) }
    }
}
