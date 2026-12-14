package com.openhwlab.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.openhwlab.BuildConfig
import com.openhwlab.R
import com.openhwlab.core.ExternalLinks
import com.openhwlab.core.MiaSettings
import com.openhwlab.core.MiaTts
import com.openhwlab.core.ThemeMode
import com.openhwlab.databinding.ActivityMiaBinding
import com.openhwlab.core.OhlLog
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Mia — My Intelligent Assistant.
 *
 * Local-first chat assistant for Ptilo. Mia answers from a built-in knowledge base or,
 * optionally, from an OpenAI-compatible endpoint the user configured (bring-your-own key).
 * She can read answers aloud with a female Australian English "Natasha"-style voice by
 * default. Nothing is sent to Ptilo's servers.
 *
 * Feature depth follows the Mia tier (student / expert / scientist) set in settings.
 */
class MiaActivity : AppCompatActivity() {

    private lateinit var b: ActivityMiaBinding
    private val io = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("ohl_prefs", Context.MODE_PRIVATE) }

    private companion object {
        const val KEY_API_KEY = "ai_api_key"
        const val KEY_BASE_URL = "ai_base_url"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (ThemeMode.isLight(this)) setTheme(R.style.Theme_OpenHardwareLab_Day)
        super.onCreate(savedInstanceState)
        b = ActivityMiaBinding.inflate(layoutInflater)
        setContentView(b.root)

        MiaTts.init(applicationContext)

        val tier = MiaSettings.getTier(this)
        b.miaSubtitle.text = "Tier: ${tier.label} • ${tier.summary}"

        b.btnMiaClose.setOnClickListener { finish() }
        b.btnMiaSettings.setOnClickListener { showSettings() }

        b.btnMiaSend.setOnClickListener { sendUserMessage() }
        b.miaInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendUserMessage(); true
            } else false
        }

        b.miaSpeakToggle.isChecked = prefs.getBoolean("mia_speak", true)
        b.miaSpeakToggle.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("mia_speak", checked).apply()
        }

        addMiaBubble("G’day. I’m Mia — your intelligent assistant for Ptilo. Ask me about sensors, NPU delegates, mesh labs, or anything on your mind.")
    }

    override fun onDestroy() {
        MiaTts.stop()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ chat

    private fun sendUserMessage() {
        val text = b.miaInput.text.toString().trim()
        if (text.isEmpty()) return
        b.miaInput.text.clear()
        addUserBubble(text)
        scrollToBottom()

        val tier = MiaSettings.getTier(this)
        val memory = MiaSettings.getMemory(this)
        val persona = MiaSettings.getPersona(this)

        io.execute {
            val reply = runCatching {
                val key = (prefs.getString(KEY_API_KEY, "") ?: "").trim()
                val base = (prefs.getString(KEY_BASE_URL, "") ?: "").trim()
                if (key.isNotEmpty() && base.isNotEmpty()) {
                    askRemote(key, base, text, persona, memory)
                } else {
                    askLocal(text, tier, memory, persona)
                }
            }.getOrDefault("Sorry, I hit an error thinking about that.")

            runOnUiThread {
                addMiaBubble(reply)
                scrollToBottom()
                if (b.miaSpeakToggle.isChecked) MiaTts.speak(this@MiaActivity, reply)
            }
        }
    }

    private fun addUserBubble(text: String) {
        val row = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8; bottomMargin = 2 }
            gravity = Gravity.END
        }
        val bubble = TextView(this).apply {
            this.text = text
            setBackgroundResource(R.drawable.bg_chat_me)
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(12, 10, 12, 10)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { width = (resources.displayMetrics.widthPixels * 0.78).toInt() }
        }
        row.addView(bubble)
        b.miaChat.addView(row)
    }

    private fun addMiaBubble(text: String) {
        val row = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 2; bottomMargin = 8 }
            gravity = Gravity.START
        }
        val bubble = TextView(this).apply {
            this.text = text
            setBackgroundResource(R.drawable.bg_chat_mia)
            setTextColor(android.graphics.Color.BLACK)
            textSize = 14f
            setPadding(12, 10, 12, 10)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { width = (resources.displayMetrics.widthPixels * 0.88).toInt() }
        }
        row.addView(bubble)
        b.miaChat.addView(row)
    }

    private fun scrollToBottom() {
        b.miaScroll.post { b.miaScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ------------------------------------------------------------------ local knowledge

    private fun askLocal(q: String, tier: MiaSettings.Tier, memory: String, persona: String): String {
        val lq = q.lowercase()
        val memLine = if (memory.isNotEmpty()) "\n\n[Remembered: $memory]" else ""

        return when {
            lq.contains("hello") || lq.contains("g'day") || lq.contains("hi mia") ->
                "G’day! I’m Mia. What can I help you with today?$memLine"

            lq.contains("version") || lq.contains("what version") ->
                "Ptilo ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}), OHWL v2 protocol, package com.openhwlab.$memLine"

            lq.contains("npu") || lq.contains("delegate") ->
                "Ptilo uses LiteRT 2.x CompiledModel for NPU/GPU/CPU delegation. Open packs (MediaTek, Google Tensor) install automatically on 64-bit; Qualcomm QNN is on-demand (~81 MB per HTP version) because it’s proprietary. ADVANCED → ACCELERATORS / NPU PACKS to manage them.$memLine"

            lq.contains("mesh") || lq.contains("offload") ->
                "Mesh Labs lets nearby Ptilo devices form lab rooms over the LAN. You can offload a module run to a capable peer (opt-in only). START MESH from the drawer, then join a room. Without a peer it falls back to local GPU → CPU.$memLine"

            lq.contains("tier") || lq.contains("student") || lq.contains("expert") || lq.contains("scientist") ->
                "Mia’s tier is $tier — ${tier.summary}. Change it in MIA SETTINGS; it also sets Ptilo’s view profile.$memLine"

            lq.contains("tts") || lq.contains("voice") || lq.contains("natasha") ->
                "Mia speaks with a female Australian English voice by default (Natasha-style). Change voice/pitch/rate in MIA SETTINGS. Read-aloud can be toggled with the switch.$memLine"

            lq.contains("drawer") || lq.contains("menu") ->
                "Drag from the left edge to open the drawer. It holds SCIENTIFIC BROWSER, ADVANCED CONTROLS, ACCELERATORS / NPU PACKS, AI ASSISTANT / OPEN CODE, and MESH LABS.$memLine"

            lq.contains("doctor") || lq.contains("diagnostic") ->
                "Run ptilo.py doctor from Termux, or use the Doctor module over OHWL (id 0x7E) for live self-diagnostics: versions, modules, NPU state, mesh peers, storage.$memLine"

            tier == MiaSettings.Tier.STUDENT -> {
                "I’m in student mode, so I’ll keep it simple. Try asking about the version, NPU delegates, or mesh labs. $memLine"
            }

            else -> {
                val kb = when {
                    lq.contains("sensor") -> "Ptilo exposes accelerometer, gyro, magnetometer, light, proximity, barometer, GPS, camera, mic, and more through OHWL modules. Rates can be set per-sensor (the old minDelay clamp was removed — 50 Hz = 20 ms listener delay)."
                    lq.contains("drive") || lq.contains("google drive") -> "Google Drive uploads use a bearer token you paste in (guided wizard), or full OAuth PKCE if you register a Cloud client ID. ptilo.py push uploads from Termux."
                    lq.contains("sdk") || lq.contains("ptilo.py") -> "The SDK is ptilo.py (one-line install). It speaks OHWL v2 to the daemon over loopback TCP 127.0.0.1:47820. Legacy ohl.py and .ohlexp scripts still work."
                    lq.contains("apk") || lq.contains("install") -> "Two APKs: arm64-v8a and armeabi-v7a. Install the one matching your device. No silent installs — you always confirm in the package installer."
                    else -> null
                }
                kb?.let { "$kb$memLine" } ?: "I’m not sure about that yet. Try asking about the version, NPU delegates, mesh labs, TTS voice, or the drawer. You can also teach me: in expert+ tier, edit my persona in settings.$memLine"
            }
        }
    }

    // ------------------------------------------------------------------ remote AI (bring-your-own endpoint)

    private fun askRemote(apiKey: String, baseUrl: String, question: String, persona: String, memory: String): String {
        return try {
            val url = URL(baseUrl.trim().removeSuffix("/") + "/v1/chat/completions")
            val conn = url.openConnection() as HttpURLConnection
            conn.apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 25000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("User-Agent", "Ptilo-Mia/${BuildConfig.VERSION_NAME}")
            }
            val system = "You are Mia, My Intelligent Assistant for Ptilo — Open Hardware Lab. ${persona.take(800)}. " +
                "User memory: ${memory.take(400)}. Keep answers concise, friendly, Australian-flavoured. " +
                "Never claim to be human. Ptilo runs locally; do not say you phone home."
            val body = """{
                "model": "auto",
                "messages": [
                    {"role": "system", "content": ${jsonEscape(system)}},
                    {"role": "user", "content": ${jsonEscape(question)}}
                ],
                "temperature": 0.7,
                "max_tokens": 400
            }""".trimIndent()
            conn.outputStream.write(body.toByteArray())
            if (conn.responseCode !in 200..299) {
                "Remote AI returned ${conn.responseCode}. Falling back to local. " +
                    askLocal(question, MiaSettings.getTier(this@MiaActivity), memory, persona)
            } else {
                java.io.BufferedReader(java.io.InputStreamReader(conn.inputStream)).use { reader ->
                    val sb = StringBuilder()
                    reader.forEachLine { sb.append(it) }
                    val json = org.json.JSONObject(sb.toString())
                    val choice = json.getJSONArray("choices").getJSONObject(0)
                    val msg = choice.getJSONObject("message").getString("content")
                    if (msg.isBlank()) "Mia didn’t say anything. Try again?" else msg
                }
            }
        } catch (e: Exception) {
            OhlLog.i("mia", "remote ask failed: ${e.message}")
            "I couldn’t reach your remote endpoint. " +
                askLocal(question, MiaSettings.getTier(this@MiaActivity), memory, persona)
        }
    }

    private fun jsonEscape(s: String): String =
        org.json.JSONObject().put("dummy", s).toString().substring(12,
            org.json.JSONObject().put("dummy", s).toString().length - 2)

    // ------------------------------------------------------------------ settings

    private fun showSettings() {
        val tier = MiaSettings.getTier(this)
        val d = AlertDialog.Builder(this)
        d.setTitle("Mia Settings")
        val scroll = ScrollView(this)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 8, 20, 8)
        }

        wrap.addView(settingLabel("TIER (complexity)"))
        val tierBtn = Button(this@MiaActivity).apply {
            text = "${tier.label} — ${tier.summary}"
            setAllCaps(false)
            textSize = 13f
        }
        tierBtn.setOnClickListener {
            val opts = MiaSettings.Tier.values().map { it.label.uppercase() }
            AlertDialog.Builder(this@MiaActivity)
                .setTitle("Choose Mia tier")
                .setItems(opts.toTypedArray()) { _, which ->
                    val newTier = MiaSettings.Tier.values()[which]
                    MiaSettings.setTier(this@MiaActivity, newTier)
                    b.miaSubtitle.text = "Tier: ${newTier.label} • ${newTier.summary}"
                    Toast.makeText(this@MiaActivity, "Mia tier: ${newTier.label}", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        wrap.addView(tierBtn)

        wrap.addView(settingLabel("VOICE (default: Natasha-style Australian English)"))
        val voiceBtn = Button(this@MiaActivity).apply {
            text = "Pick voice / pitch / rate"
            setAllCaps(false)
            textSize = 13f
        }
        voiceBtn.setOnClickListener { showVoiceSettings() }
        wrap.addView(voiceBtn)

        wrap.addView(settingLabel("PERSONA & MEMORY (expert+)"))
        val personaBtn = Button(this@MiaActivity).apply {
            text = if (MiaSettings.TierGate.personaEditing(this@MiaActivity)) "Edit persona / memory" else "Unlock with expert tier"
            setAllCaps(false)
            textSize = 13f
            isEnabled = MiaSettings.TierGate.personaEditing(this@MiaActivity)
        }
        personaBtn.setOnClickListener { showPersonaEditor() }
        wrap.addView(personaBtn)

        wrap.addView(settingLabel("ABOUT"))
        val aboutBtn = Button(this@MiaActivity).apply {
            text = "About Mia"
            setAllCaps(false)
            textSize = 13f
        }
        aboutBtn.setOnClickListener {
            AlertDialog.Builder(this@MiaActivity)
                .setTitle("About Mia")
                .setMessage(
                    "Mia — My Intelligent Assistant for Ptilo — Open Hardware Lab.\n" +
                        "Local-first AI assistant. Nothing is sent to Ptilo’s servers.\n" +
                        "Remote AI (optional): you bring your own API key + base URL.\n" +
                        "TTS default: female Australian English.\n" +
                        "Tier: ${tier.label}\n" +
                        "\nAttribution: Gorky Abrol (ImmortalBeggar) and friends · MIT"
                )
                .setPositiveButton("OK", null)
                .show()
        }
        wrap.addView(aboutBtn)

        scroll.addView(wrap)
        d.setView(scroll)
        d.setPositiveButton("Close", null)
        d.show()
    }

    private fun settingLabel(s: String): TextView {
        val t = TextView(this).apply {
            this.text = s
            setTextColor(android.graphics.Color.parseColor("#0B7FA6"))
            textSize = 11f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 8, 0, 4)
        }
        return t
    }

    private fun showVoiceSettings() {
        val d = AlertDialog.Builder(this)
        d.setTitle("Mia Voice")
        val scroll = ScrollView(this)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 8, 20, 8)
        }

        val currentVoice = MiaSettings.getTtsVoice(this@MiaActivity)
        wrap.addView(textLabel("Current voice: ${if (currentVoice.isNotEmpty()) currentVoice else "system default (Natasha-style Australian)"}"))

        val pitch = MiaSettings.getTtsPitch(this@MiaActivity)
        val rate = MiaSettings.getTtsRate(this@MiaActivity)
        wrap.addView(textLabel("Pitch: ${"%.1f".format(pitch)}    Rate: ${"%.1f".format(rate)}"))

        val testBtn = Button(this@MiaActivity).apply {
            text = "Test voice (‘G’day from Mia’)"
            setAllCaps(false)
            textSize = 13f
        }
        testBtn.setOnClickListener {
            MiaTts.speak(this@MiaActivity, "G’day from Mia. This is your voice.")
        }
        wrap.addView(testBtn)

        val resetBtn = Button(this@MiaActivity).apply {
            text = "Reset to defaults"
            setAllCaps(false)
            textSize = 13f
        }
        resetBtn.setOnClickListener {
            MiaSettings.setTtsPitch(this@MiaActivity, 1.0f)
            MiaSettings.setTtsRate(this@MiaActivity, 1.0f)
            MiaSettings.setTtsVoice(this@MiaActivity, "")
            Toast.makeText(this@MiaActivity, "Voice reset", Toast.LENGTH_SHORT).show()
        }
        wrap.addView(resetBtn)

        scroll.addView(wrap)
        d.setView(scroll)
        d.setPositiveButton("Close", null)
        d.show()
    }

    private fun showPersonaEditor() {
        if (!MiaSettings.TierGate.personaEditing(this@MiaActivity)) {
            Toast.makeText(this@MiaActivity, "Persona editing requires expert or scientist tier.", Toast.LENGTH_SHORT).show()
            return
        }
        val d = AlertDialog.Builder(this)
        d.setTitle("Mia Persona & Memory")
        val scroll = ScrollView(this)
        val edit = EditText(this@MiaActivity).apply {
            setText(MiaSettings.getPersona(this@MiaActivity) + "\n\n## Memory\n" + MiaSettings.getMemory(this@MiaActivity))
            setPadding(12, 8, 12, 8)
            textSize = 13f
        }
        val container = LinearLayout(this@MiaActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4, 4, 4, 4)
            addView(edit)
        }
        scroll.addView(container)
        d.setView(scroll)
        d.setPositiveButton("Save") { _, _ ->
            val full = edit.text.toString()
            val parts = full.split("## Memory", limit = 2)
            val persona = parts[0].trim()
            val memory = if (parts.size > 1) parts[1].trim() else ""
            MiaSettings.setPersona(this@MiaActivity, persona)
            MiaSettings.setMemory(this@MiaActivity, memory)
            Toast.makeText(this@MiaActivity, "Saved persona & memory", Toast.LENGTH_SHORT).show()
        }
        d.setNegativeButton("Cancel", null)
        d.show()
    }

    private fun textLabel(s: String): TextView {
        val t = TextView(this).apply {
            this.text = s
            setTextColor(android.graphics.Color.parseColor("#5B6774"))
            textSize = 12f
            setPadding(0, 4, 0, 4)
        }
        return t
    }
}
