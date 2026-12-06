package com.cloudredirect.app.security

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * Handles one-tap "Approva" and "Blocca" actions directly from the Android notification panel.
 */
class AppApprovalReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_APPROVE = "com.cloudredirect.app.ACTION_APPROVE_APP"
        const val ACTION_BLOCK = "com.cloudredirect.app.ACTION_BLOCK_APP"
        const val EXTRA_PACKAGE = "package_name"
        const val EXTRA_LABEL = "app_label"
        const val EXTRA_CERT = "cert_sha256"
        const val EXTRA_NOTIF_ID = "notif_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        if (pkg.isBlank()) return
        val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().ifBlank { pkg }
        val cert = intent.getStringExtra(EXTRA_CERT).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, AppApprovalStore.NOTIF_APPROVAL_ID)

        when (intent.action) {
            ACTION_APPROVE -> {
                val pending = AppApprovalStore.listPending(context).firstOrNull { it.packageName == pkg }
                if (pending != null) {
                    AppApprovalStore.approveApp(context, pending, setOf("*"))
                } else if (cert.isNotBlank()) {
                    AppApprovalStore.approveApp(
                        context,
                        PendingAppRequest(pkg, label, cert, "*", System.currentTimeMillis() / 1000L),
                        setOf("*")
                    )
                }
                Toast.makeText(context, context.getString(com.cloudredirect.app.R.string.android_approval_approved_toast, label), Toast.LENGTH_SHORT).show()
            }
            ACTION_BLOCK -> {
                AppApprovalStore.blockApp(context, pkg, label, cert)
                Toast.makeText(context, context.getString(com.cloudredirect.app.R.string.android_approval_blocked_toast, label), Toast.LENGTH_SHORT).show()
            }
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(notifId)
    }
}
