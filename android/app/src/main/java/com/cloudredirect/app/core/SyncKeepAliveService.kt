package com.cloudredirect.app.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.cloudredirect.app.ui.MainActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Short-lived foreground service that runs ONLY while an active operation (migration,
 * sync, or OAuth login) is in progress, showing live progress percentage in the notification.
 * Stops itself immediately when idle so the app uses zero background battery.
 */
class SyncKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "cloudredirect_sync_active"
        private const val NOTIF_ID = 4100
        private const val ACTION_STOP = "com.cloudredirect.app.STOP_KEEPALIVE"
        private val stateLock = Any()
        private var refCount = 0
        private var foregroundActive = false
        private val channelCreated = AtomicBoolean(false)

        fun acquire(
            ctx: Context,
            message: String = ctx.getString(com.cloudredirect.app.R.string.android_sync_in_progress),
            percent: Int = -1
        ) {
            val appCtx = ctx.applicationContext
            val shouldStart: Boolean
            synchronized(stateLock) {
                refCount++
                shouldStart = (refCount == 1)
            }
            if (shouldStart) {
                val intent = Intent(appCtx, SyncKeepAliveService::class.java).apply {
                    putExtra("msg", message)
                    putExtra("percent", percent)
                }
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appCtx.startForegroundService(intent)
                    } else {
                        appCtx.startService(intent)
                    }
                }
            } else {
                updateProgress(appCtx, message, percent)
            }
        }

        fun updateProgress(ctx: Context, message: String, percent: Int) {
            synchronized(stateLock) {
                if (refCount <= 0) return
            }
            val appCtx = ctx.applicationContext
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            runCatching { nm.notify(NOTIF_ID, buildNotification(appCtx, message, percent)) }
        }

        fun release(ctx: Context) {
            val appCtx = ctx.applicationContext
            val shouldStop: Boolean
            val alreadyForeground: Boolean
            synchronized(stateLock) {
                if (refCount > 0) refCount--
                shouldStop = (refCount == 0)
                alreadyForeground = foregroundActive
            }
            if (shouldStop) {
                if (alreadyForeground) {
                    runCatching { appCtx.stopService(Intent(appCtx, SyncKeepAliveService::class.java)) }
                    val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    runCatching { nm?.cancel(NOTIF_ID) }
                } else {
                    // Service may still be starting after startForegroundService(); let onStartCommand
                    // call startForeground() first and immediately stopSelf() to prevent
                    // ForegroundServiceDidNotStartInTimeException on Android 12+.
                    runCatching {
                        appCtx.startService(Intent(appCtx, SyncKeepAliveService::class.java).apply {
                            action = ACTION_STOP
                        })
                    }
                }
            }
        }

        inline fun <T> hold(
            ctx: Context,
            message: String = ctx.getString(com.cloudredirect.app.R.string.android_sync_in_progress),
            percent: Int = -1,
            block: () -> T
        ): T {
            acquire(ctx, message, percent)
            return try {
                block()
            } finally {
                release(ctx)
            }
        }

        private fun ensureChannel(ctx: Context, nm: NotificationManager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && channelCreated.compareAndSet(false, true)) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        ctx.getString(com.cloudredirect.app.R.string.android_sync_notif_channel),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }

        private fun buildNotification(ctx: Context, msg: String, percent: Int): Notification {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannel(ctx, nm)
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val pi = PendingIntent.getActivity(
                ctx, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (percent in 0..100) "CloudRedirect • $percent%" else "CloudRedirect"
            return NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(msg)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .apply {
                    if (percent in 0..100) setProgress(100, percent, false)
                    else setProgress(0, 0, true)
                }
                .build()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val msg = intent?.getStringExtra("msg") ?: getString(com.cloudredirect.app.R.string.android_sync_in_progress)
        val pct = intent?.getIntExtra("percent", -1) ?: -1
        val notif = buildNotification(this, msg, pct)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val shouldStopNow = synchronized(stateLock) {
            foregroundActive = true
            refCount <= 0 || intent?.action == ACTION_STOP
        }
        if (shouldStopNow) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            foregroundActive = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
