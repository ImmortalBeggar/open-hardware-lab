package com.openhwlab.core

import android.content.Context

/**
 * UI complexity profiles. "novice" hides advanced panels; "researcher" shows everything.
 * Stored as a pref so the choice survives restart.
 */
object ViewProfile {
    private const val PREFS = "ohl_prefs"
    private const val KEY = "view_profile"

    enum class Profile(val label: String) {
        NOVICE("novice"),
        CURIOUS("curious scholar"),
        EXPERT("expert / coding tinkerer"),
        RESEARCHER("researcher / unconventional");

        companion object {
            fun from(s: String?): Profile = values().firstOrNull { it.label == s || it.name.equals(s, true) } ?: NOVICE
        }
    }

    fun get(ctx: Context): Profile =
        Profile.from(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

    fun set(ctx: Context, p: Profile) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, p.label).apply()
    }

    fun showCompute(p: Profile) = p != Profile.NOVICE
    fun showLab(p: Profile) = p != Profile.NOVICE
    fun showLogs(p: Profile) = p == Profile.EXPERT || p == Profile.RESEARCHER
    fun showAdvancedCards(p: Profile) = p == Profile.EXPERT || p == Profile.RESEARCHER
}
