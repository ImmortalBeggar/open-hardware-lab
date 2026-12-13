package com.openhwlab.core

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate

/**
 * Day/night theme preference. Defaults to the dark lab look, so a fresh install
 * always starts dark regardless of the system setting. "system" follows Android.
 */
object ThemeMode {
    private const val PREFS = "ohl_prefs"
    private const val KEY = "theme_mode"

    enum class Mode(val label: String) {
        DARK("dark"),
        LIGHT("light"),
        SYSTEM("system");

        companion object {
            fun from(s: String?): Mode = values().firstOrNull { it.label == s || it.name.equals(s, true) } ?: DARK
        }
    }

    fun get(ctx: Context): Mode =
        Mode.from(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

    fun set(ctx: Context, m: Mode) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, m.label).apply()
    }

    fun apply(m: Mode) {
        AppCompatDelegate.setDefaultNightMode(
            when (m) {
                Mode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
                Mode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                Mode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    /** True when the current choice renders the light palette. */
    fun isLight(ctx: Context): Boolean = when (get(ctx)) {
        Mode.LIGHT -> true
        Mode.DARK -> false
        Mode.SYSTEM -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_NO
    }

    fun next(ctx: Context): Mode {
        val all = Mode.values()
        return all[(all.indexOf(get(ctx)) + 1) % all.size]
    }
}
