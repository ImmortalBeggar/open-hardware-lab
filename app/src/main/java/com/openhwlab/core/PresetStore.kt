package com.openhwlab.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * User-defined presets: a combination of enabled modules plus their sample rates.
 *
 * A preset is captured from the current module list ("SAVE CURRENT") and can be re-applied
 * later by tapping its name. The last applied preset is remembered and restored when the
 * app starts again (it becomes the default).
 *
 * Storage: SharedPreferences "ohl_prefs", key "presets" -> JSONArray of
 *   {"n": "name", "e": [{"id":"0x20","e":true,"r":50}, ...]}
 */
object PresetStore {

    private const val PREFS = "ohl_prefs"
    private const val KEY_PRESETS = "presets"
    private const val KEY_LAST = "lastPreset"

    data class Entry(val enabled: Boolean, val rateHz: Int?) // rateHz null = leave rate unchanged

    fun list(ctx: android.content.Context): List<String> {
        val arr = load(ctx) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("n") }
    }

    fun last(ctx: android.content.Context): String? {
        return ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .getString(KEY_LAST, null)
    }

    fun setLast(ctx: android.content.Context, name: String?) {
        ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST, name).apply()
    }

    /** All entries for a preset, or empty map when the name is unknown. */
    fun load(ctx: android.content.Context, name: String): Map<Byte, Entry> {
        val arr = load(ctx) ?: return emptyMap()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            if (p.optString("n") != name) continue
            val out = LinkedHashMap<Byte, Entry>()
            val es = p.optJSONArray("e") ?: continue
            for (j in 0 until es.length()) {
                val e = es.optJSONObject(j) ?: continue
                val id = e.optString("id", "0x00")
                val b = try { id.toInt(16) } catch (t: NumberFormatException) { 0 }
                out[b.toByte()] = Entry(
                    e.optBoolean("e", false),
                    if (e.has("r") && !e.isNull("r")) e.getInt("r") else null
                )
            }
            return out
        }
        return emptyMap()
    }

    fun save(ctx: android.content.Context, name: String, entries: Map<Byte, Entry>) {
        val arr = JSONArray()
        for ((k, v) in entries) {
            val e = JSONObject()
            e.put("id", k.toString())
            e.put("e", v.enabled)
            if (v.rateHz != null) e.put("r", v.rateHz)
            arr.put(e)
        }
        val all = load(ctx) ?: JSONArray()
        val p = JSONObject()
        p.put("n", name)
        p.put("e", arr)
        all.put(p)
        save(ctx, all)
        setLast(ctx, name)
    }

    fun delete(ctx: android.content.Context, name: String) {
        val arr = load(ctx) ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            if (p.optString("n") == name) continue
            out.put(p)
        }
        save(ctx, out)
        val last = last(ctx)
        if (last == name) setLast(ctx, null)
    }

    // ------------------------------------------------------------------ storage
    private fun load(ctx: android.content.Context): JSONArray? {
        val raw = ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .getString(KEY_PRESETS, null) ?: return null
        return runCatching { JSONArray(raw) }.getOrNull()
    }

    private fun save(ctx: android.content.Context, arr: JSONArray) {
        ctx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putString(KEY_PRESETS, arr.toString()).apply()
    }
}
