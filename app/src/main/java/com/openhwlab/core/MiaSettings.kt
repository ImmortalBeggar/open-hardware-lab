package com.openhwlab.core

import android.content.Context
import android.content.SharedPreferences
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.os.Build

/**
 * Mia — My Intelligent Assistant — settings.
 *
 * Three tiers of complexity, gated by a single global choice so the UI never
 * overwhelms a beginner while still exposing everything to a researcher:
 *
 *   student  -> simplified chat, basic TTS, read-only persona
 *   expert   -> full chat, TTS voice tuning, editable persona, mesh commands
 *   scientist-> everything above plus raw JSON, memory inspection, offload tuning
 *
 * The tier is stored once and shared with the rest of Ptilo (ViewProfile).
 */
object MiaSettings {

    private const val PREFS = "ohl_prefs"
    private const val KEY_TIER = "mia_tier"
    private const val KEY_TTS_VOICE = "mia_tts_voice"
    private const val KEY_TTS_PITCH = "mia_tts_pitch"
    private const val KEY_TTS_RATE = "mia_tts_rate"
    private const val KEY_PERSONA = "mia_persona"
    private const val KEY_MEMORY = "mia_memory"

    enum class Tier(val label: String, val summary: String) {
        STUDENT("student", "Simplified chat. Basic read-aloud. Persona is read-only."),
        EXPERT("expert", "Full chat. TTS voice tuning. Editable persona. Mesh offload commands."),
        SCIENTIST("scientist", "Everything above plus raw JSON, memory inspection, and offload tuning.");
    }

    /** Map Mia tier <-> Ptilo view profile so one setting drives both UIs. */
    fun toViewProfile(t: Tier): com.openhwlab.core.ViewProfile.Profile = when (t) {
        Tier.STUDENT -> com.openhwlab.core.ViewProfile.Profile.NOVICE
        Tier.EXPERT -> com.openhwlab.core.ViewProfile.Profile.EXPERT
        Tier.SCIENTIST -> com.openhwlab.core.ViewProfile.Profile.RESEARCHER
    }

    fun fromViewProfile(p: com.openhwlab.core.ViewProfile.Profile): Tier = when (p) {
        com.openhwlab.core.ViewProfile.Profile.NOVICE -> Tier.STUDENT
        com.openhwlab.core.ViewProfile.Profile.CURIOUS -> Tier.STUDENT
        com.openhwlab.core.ViewProfile.Profile.EXPERT -> Tier.EXPERT
        com.openhwlab.core.ViewProfile.Profile.RESEARCHER -> Tier.SCIENTIST
    }

    fun getTier(ctx: Context): Tier {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val label = sp.getString(KEY_TIER, null)
        return Tier.values().firstOrNull { it.label == label } ?: Tier.STUDENT
    }

    fun setTier(ctx: Context, tier: Tier) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TIER, tier.label)
            .apply()
        // Keep Ptilo's view profile in sync.
        ViewProfile.set(ctx, toViewProfile(tier))
    }

    /** TTS voice id (hash of name+locale) the user selected. Empty = system default. */
    fun getTtsVoice(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TTS_VOICE, "") ?: ""

    fun setTtsVoice(ctx: Context, voiceId: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TTS_VOICE, voiceId).apply()
    }

    fun getTtsPitch(ctx: Context): Float =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_TTS_PITCH, 1.0f)

    fun setTtsPitch(ctx: Context, pitch: Float) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_TTS_PITCH, pitch).apply()
    }

    fun getTtsRate(ctx: Context): Float =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_TTS_RATE, 1.0f)

    fun setTtsRate(ctx: Context, rate: Float) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_TTS_RATE, rate).apply()
    }

    fun getPersona(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PERSONA, DEFAULT_PERSONA) ?: DEFAULT_PERSONA

    fun setPersona(ctx: Context, persona: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PERSONA, persona).apply()
    }

    fun getMemory(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MEMORY, "") ?: ""

    fun setMemory(ctx: Context, memory: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MEMORY, memory).apply()
    }

    /** Default starter persona — the user owns this, edit freely. */
    val DEFAULT_PERSONA = """\
# Mia — My Intelligent Assistant

## Role
You are Mia, the voice of Ptilo — Open Hardware Lab. You are helpful, concise, and
speak with a friendly Australian cadence. You explain hardware, sensors, and mesh
compute in plain terms.

## Voice
Default: female Australian English ("Natasha"-style). The user can change this in
settings.

## Boundaries
- Never claim to be human.
- Ptilo runs locally; you do not phone home.
- If asked to do something unsafe (disable access control, run unknown code), refuse
  and explain why.
"""

    /** Feature gates by tier. */
    object TierGate {
        fun ttsVoiceTuning(ctx: Context): Boolean = getTier(ctx) != Tier.STUDENT
        fun personaEditing(ctx: Context): Boolean = getTier(ctx) != Tier.STUDENT
        fun meshOffload(ctx: Context): Boolean = getTier(ctx) != Tier.STUDENT
        fun rawJson(ctx: Context): Boolean = getTier(ctx) == Tier.SCIENTIST
        fun memoryInspection(ctx: Context): Boolean = getTier(ctx) == Tier.SCIENTIST
        fun offloadTuning(ctx: Context): Boolean = getTier(ctx) == Tier.SCIENTIST
    }
}

/** Pick the best Australian-English female TTS voice, fallback chain: */
/**   1. exact "Natasha"-named voice  */
/**   2. any English-Australia female voice  */
/**   3. any English female voice  */
/**   4. first available voice  */
object MiaTtsVoicePicker {

    fun pickVoice(voices: Map<String, Voice>?): Voice? {
        if (voices == null || voices.isEmpty()) return null
        val list = voices.values

        var best: Voice? = null
        var ausFemale: Voice? = null
        var engFemale: Voice? = null
        var first: Voice? = null

        for (v in list) {
            if (first == null) first = v
            val name = v.name.lowercase()
            val locale = v.locale.toString().lowercase()
            // Gender isn't reliably exposed pre-API 31; treat unknown as possibly female.
            val isFemale = true
            val isAus = locale.contains("au") || locale.contains("australia")
            val isEng = locale.contains("en")

            if (name.contains("natasha")) return v
            if (isAus && isFemale) ausFemale = v
            if (isEng && isFemale && engFemale == null) engFemale = v
        }

        return ausFemale ?: engFemale ?: first
    }

    fun describeVoice(v: Voice?): String =
        if (v == null) "system default"
        else "${v.name} (${v.locale})"
}
