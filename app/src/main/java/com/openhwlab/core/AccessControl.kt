package com.openhwlab.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Consent gate for external clients (Termux, scripts, anything speaking OHWL).
 *
 * Why this exists: the daemon's token lives in Downloads/ohl_token.txt, which every app on
 * the phone can read. Loopback TCP is reachable by every app too, and Android will not tell
 * a server which UID connected (/proc/net/tcp is not readable). So the app cannot
 * cryptographically identify the caller.
 *
 * What it can do is refuse to act silently: sensitive operations raise a notification that
 * names the requesting client and the exact action, and nothing happens until the user taps
 * APPROVE. A client label is self-declared, so treat it as a hint, not proof — the action in
 * the notification is the thing the user is actually approving.
 *
 * Policies (set in the app):
 *   ASK    prompt for anything not already granted (default)
 *   ALLOW  allow everything (convenient, weaker)
 *   DENY   refuse everything external
 *
 * Grants are per client label and can be: one session (15 min), always (allow list), or
 * blocked. Everything is revocable from the app.
 */
object AccessControl {

    private const val PREFS = "ohl_prefs"
    private const val KEY_MODE = "access_mode"
    private const val KEY_RULES = "access_rules"

    const val MODE_ASK = "ask"
    const val MODE_ALLOW = "allow"
    const val MODE_DENY = "deny"

    const val SESSION_MS = 15L * 60 * 1000
    private const val PROMPT_TIMEOUT_MS = 30_000L

    const val CHANNEL_ID = "ohl_access"
    private const val NOTIF_BASE = 7100

    enum class Decision { ALLOWED, DENIED, TIMEOUT, NO_NOTIFICATIONS }

    private class Pending(
        val label: String,
        val summary: String,
        val latch: CountDownLatch = CountDownLatch(1)
    ) {
        @Volatile var decision: Decision? = null
        val id: Int = nextId.incrementAndGet()
        companion object {
            private val nextId = java.util.concurrent.atomic.AtomicInteger(NOTIF_BASE)
        }
    }

    /** label -> expiry (session grants) */
    private val sessions = ConcurrentHashMap<String, Long>()
    /** notification id -> pending request */
    private val pending = ConcurrentHashMap<Int, Pending>()
    @Volatile private var lastDeniedReason: String? = null

    // ------------------------------------------------------------------ policy
    fun mode(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MODE, MODE_ASK) ?: MODE_ASK

    fun setMode(ctx: Context, mode: String) {
        val safe = when (mode) {
            MODE_ALLOW, MODE_DENY -> mode
            else -> MODE_ASK
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODE, safe).apply()
        if (safe != MODE_ASK) {
            sessions.clear()
            cancelAll(ctx)
        }
        OhlLog.i("access", "mode -> $safe")
    }

    /** label -> "allow" | "deny" */
    fun rules(ctx: Context): Map<String, String> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RULES, "{}") ?: "{}"
        val out = LinkedHashMap<String, String>()
        runCatching {
            val o = JSONObject(raw)
            for (k in o.keys()) out[k] = o.optString(k, "deny")
        }
        return out
    }

    private fun saveRules(ctx: Context, rules: Map<String, String>) {
        val o = JSONObject()
        for ((k, v) in rules) o.put(k, v)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_RULES, o.toString()).apply()
    }

    fun setRule(ctx: Context, label: String, allow: Boolean) {
        val r = LinkedHashMap(rules(ctx))
        r[label] = if (allow) "allow" else "deny"
        saveRules(ctx, r)
        OhlLog.i("access", "rule $label -> ${if (allow) "allow" else "deny"}")
    }

    fun clearRule(ctx: Context, label: String) {
        val r = LinkedHashMap(rules(ctx))
        r.remove(label)
        saveRules(ctx, r)
        sessions.remove(label)
    }

    fun clearAll(ctx: Context) {
        saveRules(ctx, emptyMap())
        sessions.clear()
        cancelAll(ctx)
    }

    fun activeSessions(): Map<String, Long> {
        val now = System.currentTimeMillis()
        return sessions.filterValues { it > now }.toSortedMap()
    }

    fun activeSessionLabels(): List<String> = activeSessions().keys.toList()

    private fun hasSession(label: String): Boolean {
        val exp = sessions[label] ?: return false
        if (exp < System.currentTimeMillis()) { sessions.remove(label); return false }
        return true
    }

    private fun grantSession(label: String) {
        sessions[label] = System.currentTimeMillis() + SESSION_MS
    }

    // ------------------------------------------------------------------ gate
    /**
     * Decide whether [label] may perform [summary]. Blocks (on the caller's thread) while a
     * notification is waiting for an answer, so the shell gets a definite reply.
     */
    fun guard(ctx: Context, label: String, ip: String, summary: String): Decision {
        val m = mode(ctx)
        if (m == MODE_ALLOW) return Decision.ALLOWED
        if (m == MODE_DENY) return deny("access policy is DENY")

        val rule = rules(ctx)[label]
        if (rule == "allow") return Decision.ALLOWED
        if (rule == "deny") return deny("client \"$label\" is blocked")

        if (hasSession(label)) return Decision.ALLOWED

        if (!notificationsEnabled(ctx)) return Decision.NO_NOTIFICATIONS

        val p = Pending(label, summary)
        pending[p.id] = p
        try {
            postPrompt(ctx, p)
            val answered = p.latch.await(PROMPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val d = p.decision
            if (!answered || d == null) {
                cancel(ctx, p.id)
                return deny("no answer in time")
            }
            return d
        } catch (t: Throwable) {
            OhlLog.i("access", "prompt failed: ${t.message}")
            return deny("approval unavailable: ${t.message}")
        } finally {
            pending.remove(p.id)
            cancel(ctx, p.id)
        }
    }

    private fun deny(why: String): Decision {
        lastDeniedReason = why
        return Decision.DENIED
    }

    fun denialReason(): String? = lastDeniedReason

    /** Called by the notification actions. */
    fun resolve(notificationId: Int, action: String) {
        val p = pending[notificationId] ?: return
        when (action) {
            ACTION_ALLOW_ONCE -> {
                grantSession(p.label)
                p.decision = Decision.ALLOWED
            }
            ACTION_ALLOW_ALWAYS -> {
                AppCtx.get()?.let { setRule(it, p.label, true) }
                grantSession(p.label)
                p.decision = Decision.ALLOWED
            }
            ACTION_DENY -> {
                AppCtx.get()?.let { setRule(it, p.label, false) }
                p.decision = Decision.DENIED
                lastDeniedReason = "declined by user"
            }
            else -> return
        }
        p.latch.countDown()
    }

    fun pendingCount(): Int = pending.size

    fun cancelPending() {
        for (id in pending.keys) abort(id)
    }

    /** Drop outstanding prompts without recording a rule (mode switches, shutdown). */
    private fun cancelAll(ctx: Context) {
        for (id in pending.keys) abort(id)
    }

    fun abort(id: Int) {
        val p = pending[id] ?: return
        p.decision = Decision.DENIED
        p.latch.countDown()
        pending.remove(id)
    }

    fun cancel(ctx: Context, id: Int) {
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(id)
        }
    }

    // ------------------------------------------------------------------ notifications
    const val ACTION_ALLOW_ONCE = "com.openhwlab.access.ALLOW_ONCE"
    const val ACTION_ALLOW_ALWAYS = "com.openhwlab.access.ALLOW_ALWAYS"
    const val ACTION_DENY = "com.openhwlab.access.DENY"
    const val EXTRA_NOTIF_ID = "notif_id"
    const val EXTRA_ACTION = "action"

    private fun notificationsEnabled(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            return nm.areNotificationsEnabled()
        }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.areNotificationsEnabled()
    }

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "Access requests", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Shown when a shell or app wants to use the lab"
            enableVibration(true)
        }
        nm.createNotificationChannel(ch)
    }

    private fun postPrompt(ctx: Context, p: Pending) {
        ensureChannel(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

        fun pi(action: String): PendingIntent {
            val i = Intent(ctx, AccessDecisionReceiver::class.java).apply {
                this.action = action
                putExtra(EXTRA_NOTIF_ID, p.id)
                putExtra(EXTRA_ACTION, action)
            }
            return PendingIntent.getBroadcast(ctx, p.id * 10 + action.hashCode().and(0xF), i, flags)
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(ctx)
        }
        fun action(title: String, intent: PendingIntent): Notification.Action =
            if (Build.VERSION.SDK_INT >= 23) {
                Notification.Action.Builder(null as android.graphics.drawable.Icon?, title, intent).build()
            } else {
                @Suppress("DEPRECATION")
                Notification.Action.Builder(android.R.drawable.ic_lock_lock, title, intent).build()
            }

        val open = PendingIntent.getActivity(
            ctx, p.id, Intent(ctx, com.openhwlab.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags
        )

        builder.setContentTitle("Access request: ${p.label}")
            .setContentText(p.summary)
            .setStyle(Notification.BigTextStyle().bigText(p.summary))
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOngoing(false)
            .setPriority(Notification.PRIORITY_HIGH)
            .addAction(action("ALLOW ONCE", pi(ACTION_ALLOW_ONCE)))
            .addAction(action("ALWAYS", pi(ACTION_ALLOW_ALWAYS)))
            .addAction(action("DENY", pi(ACTION_DENY)))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        nm.notify(p.id, builder.build())
        OhlLog.i("access", "prompt #${p.id} from ${p.label}: ${p.summary}")
    }

    // ------------------------------------------------------------------ reporting
    fun statusJson(ctx: Context): JSONObject {
        val o = JSONObject()
        o.put("mode", mode(ctx))
        o.put("pending", pendingCount())
        val r = JSONObject()
        for ((k, v) in rules(ctx)) r.put(k, v)
        o.put("rules", r)
        val a = JSONArray()
        activeSessionLabels().forEach { a.put(it) }
        o.put("sessions", a)
        o.put("note", "labels are self-declared; the notification names the requested action")
        return o
    }
}
