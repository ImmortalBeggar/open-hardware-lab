package com.openhwlab.core

import android.content.Context

/**
 * Cloud shell / VM target config. Used to build an ssh command for streaming or remote work.
 * Actual SSH execution is delegated to Termux/ssh on the device (no SSH lib bundled).
 */
object CloudShell {
    private const val PREFS = "ohl_prefs"
    private const val K_HOST = "cloud_host"
    private const val K_USER = "cloud_user"
    private const val K_PORT = "cloud_port"
    private const val K_KEY = "cloud_key"

    data class Cfg(val host: String, val user: String, val port: Int, val keyPath: String)

    fun get(ctx: Context): Cfg {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Cfg(
            p.getString(K_HOST, "") ?: "",
            p.getString(K_USER, "") ?: "",
            p.getInt(K_PORT, 22),
            p.getString(K_KEY, "") ?: ""
        )
    }

    fun set(ctx: Context, c: Cfg) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_HOST, c.host.trim())
            .putString(K_USER, c.user.trim())
            .putInt(K_PORT, c.port)
            .putString(K_KEY, c.keyPath.trim())
            .apply()
    }

    fun sshCommand(c: Cfg): String {
        if (c.host.isBlank()) return ""
        val user = if (c.user.isBlank()) "" else "${c.user}@"
        val key = if (c.keyPath.isBlank()) "" else "-i ${c.keyPath} "
        val port = if (c.port == 22) "" else "-p ${c.port} "
        return "ssh ${key}${port}${user}${c.host}"
    }

    /** Arguments for Termux's ssh binary (no shell quoting needed). */
    fun sshArgs(c: Cfg): Array<String> {
        if (c.host.isBlank()) return emptyArray()
        val out = ArrayList<String>()
        if (c.keyPath.isNotBlank()) { out.add("-i"); out.add(c.keyPath) }
        if (c.port != 22) { out.add("-p"); out.add(c.port.toString()) }
        out.add(if (c.user.isBlank()) c.host else "${c.user}@${c.host}")
        return out.toTypedArray()
    }
}
