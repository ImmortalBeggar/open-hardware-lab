package com.openhwlab.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.NotificationManager

/**
 * Handles the APPROVE / ALWAYS / DENY buttons on an access-request notification.
 * Not exported: only the PendingIntents created by [AccessControl] can reach it.
 */
class AccessDecisionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        AppCtx.init(ctx.applicationContext)
        val id = intent.getIntExtra(AccessControl.EXTRA_NOTIF_ID, -1)
        val action = intent.getStringExtra(AccessControl.EXTRA_ACTION) ?: intent.action ?: return
        if (id < 0) return
        AccessControl.resolve(id, action)
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(id)
        }
        val verb = when (action) {
            AccessControl.ACTION_ALLOW_ONCE -> "allowed for 15 minutes"
            AccessControl.ACTION_ALLOW_ALWAYS -> "always allowed"
            AccessControl.ACTION_DENY -> "denied"
            else -> "handled"
        }
        OhlLog.i("access", "request #$id $verb")
    }
}
