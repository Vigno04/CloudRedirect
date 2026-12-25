package com.cloudredirect.app.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.cloudredirect.app.R
import com.cloudredirect.app.ui.MainActivity

/**
 * Posts user-visible Android notifications for cloud authentication expiry (e.g. Google OAuth
 * 7-day refresh token expiration), sync errors, locally queued saves, and recovery completions.
 */
object SyncNotificationManager {

    private const val CHANNEL_ERRORS = "cloudredirect_sync_errors"
    private const val CHANNEL_RECOVERY = "cloudredirect_sync_recovery"

    private const val NOTIF_AUTH_EXPIRED_ID = 4100
    private const val NOTIF_RECOVERY_ID = 4101
    private const val NOTIF_SYNC_ERROR_BASE = 4400

    private const val AUTH_COOLDOWN_MS = 15L * 60L * 1000L

    private fun notifPrefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("cloudredirect_notif_state", Context.MODE_PRIVATE)

    private fun gameErrorNotifId(system: String, gameId: String): Int =
        NOTIF_SYNC_ERROR_BASE + (("${system.lowercase()}/$gameId").hashCode() and 0x0FFF)

    private fun ensureChannels(ctx: Context, nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(CHANNEL_ERRORS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ERRORS,
                        ctx.getString(R.string.android_notif_sync_errors_channel),
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            if (nm.getNotificationChannel(CHANNEL_RECOVERY) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_RECOVERY,
                        ctx.getString(R.string.android_notif_sync_recovery_channel),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    fun notifyAuthExpired(
        ctx: Context,
        provider: String,
        detail: String = "",
        pendingCount: Int = PendingUploadStore.count(ctx),
        force: Boolean = false
    ) {
        val prefs = notifPrefs(ctx)
        val now = System.currentTimeMillis()
        val last = prefs.getLong("last_auth_expired_notif_ms", 0L)
        if (!force && last > 0L && now - last < AUTH_COOLDOWN_MS) return
        prefs.edit().putLong("last_auth_expired_notif_ms", now).apply()

        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannels(ctx, nm)

        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "settings")
            putExtra("open_action", "reauth")
        }
        val pi = PendingIntent.getActivity(
            ctx,
            NOTIF_AUTH_EXPIRED_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val provLabel = provider.uppercase()
        val body = if (pendingCount > 0) {
            ctx.getString(R.string.android_notif_auth_expired_body_pending, provLabel, pendingCount.toString())
        } else {
            ctx.getString(R.string.android_notif_auth_expired_body, provLabel)
        }
        val fullBody = if (detail.isNotBlank()) "$body\n($detail)" else body

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ERRORS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(ctx.getString(R.string.android_notif_auth_expired_title, provLabel))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(NOTIF_AUTH_EXPIRED_ID, notif) }
    }

    fun cancelAuthExpired(ctx: Context) {
        notifPrefs(ctx).edit().remove("last_auth_expired_notif_ms").apply()
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(NOTIF_AUTH_EXPIRED_ID) }
    }

    fun notifyUploadQueuedError(
        ctx: Context,
        system: String,
        gameId: String,
        displayName: String,
        reason: String,
        authExpired: Boolean,
        deferredWifi: Boolean
    ) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannels(ctx, nm)

        val notifId = gameErrorNotifId(system, gameId)
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "games")
            if (authExpired) putExtra("open_action", "reauth")
        }
        val pi = PendingIntent.getActivity(
            ctx,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (deferredWifi) {
            ctx.getString(R.string.android_notif_upload_deferred_title, displayName)
        } else {
            ctx.getString(R.string.android_notif_upload_queued_title, displayName)
        }
        val body = when {
            authExpired -> ctx.getString(R.string.android_notif_upload_queued_auth_body)
            deferredWifi -> ctx.getString(R.string.android_notif_upload_deferred_body)
            reason.isNotBlank() -> ctx.getString(R.string.android_notif_upload_queued_reason_body, reason)
            else -> ctx.getString(R.string.android_notif_upload_queued_offline_body)
        }

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ERRORS)
            .setSmallIcon(if (deferredWifi) android.R.drawable.stat_sys_upload_done else android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (deferredWifi) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(notifId, notif) }
    }

    fun notifyPullError(
        ctx: Context,
        system: String,
        gameId: String,
        displayName: String,
        reason: String,
        authExpired: Boolean,
        usedLocalPending: Boolean
    ) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannels(ctx, nm)

        val notifId = gameErrorNotifId(system, gameId)
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", if (authExpired) "settings" else "games")
            if (authExpired) putExtra("open_action", "reauth")
        }
        val pi = PendingIntent.getActivity(
            ctx,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = ctx.getString(R.string.android_notif_pull_error_title, displayName)
        val body = when {
            usedLocalPending && authExpired -> ctx.getString(R.string.android_notif_pull_local_auth_body)
            usedLocalPending -> ctx.getString(R.string.android_notif_pull_local_offline_body)
            authExpired -> ctx.getString(R.string.android_notif_pull_auth_body)
            reason.isNotBlank() -> ctx.getString(R.string.android_notif_pull_error_reason_body, reason)
            else -> ctx.getString(R.string.android_notif_pull_offline_body)
        }

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ERRORS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(notifId, notif) }
    }

    fun notifySyncConflict(
        ctx: Context,
        system: String,
        gameId: String,
        displayName: String,
        cloudCn: Long,
        cloudDeviceName: String
    ) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannels(ctx, nm)

        val notifId = gameErrorNotifId(system, gameId)
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "games")
            putExtra("open_action", "resolve_conflict")
        }
        val pi = PendingIntent.getActivity(
            ctx,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val devLabel = cloudDeviceName.ifBlank { ctx.getString(R.string.android_conflict_unknown_device) }
        val title = ctx.getString(R.string.android_notif_conflict_title, displayName)
        val body = ctx.getString(R.string.android_notif_conflict_body, cloudCn.toString(), devLabel)

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ERRORS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(notifId, notif) }
    }

    fun cancelGameSyncError(ctx: Context, system: String, gameId: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.cancel(gameErrorNotifId(system, gameId)) }
    }

    fun notifyPendingUploadsRecovered(ctx: Context, uploadedCount: Int) {
        if (uploadedCount <= 0) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannels(ctx, nm)

        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "games")
        }
        val pi = PendingIntent.getActivity(
            ctx,
            NOTIF_RECOVERY_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = ctx.getString(R.string.android_notif_uploads_recovered_title)
        val body = ctx.getString(R.string.android_notif_uploads_recovered_body, uploadedCount.toString())
        val notif = NotificationCompat.Builder(ctx, CHANNEL_RECOVERY)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(NOTIF_RECOVERY_ID, notif) }
    }
}
