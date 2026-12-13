package com.openhwlab.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.openhwlab.BuildConfig
import com.openhwlab.R
import com.openhwlab.core.ExternalLinks
import com.openhwlab.core.ThemeMode
import com.openhwlab.databinding.ActivityAiAssistantBinding
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Optional AI assistant with an "open code" HTML section.
 *
 * Two paths, neither of which requires a layperson to write code:
 *   1. AI: enter an API key + base URL for any OpenAI-compatible endpoint and ask a
 *      question. Ptilo never ships a key; the user brings their own.
 *   2. Open code: a base HTML block that can be copied, reset, or opened in the system
 *      browser (or Ptilo's scientific browser). Nothing is compiled or obfuscated.
 *
 * Everything is persisted in prefs and never sent to Ptilo's servers (there are none).
 */
class AiAssistantActivity : AppCompatActivity() {

    private lateinit var b: ActivityAiAssistantBinding
    private val io = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("ohl_prefs", MODE_PRIVATE) }

    private companion object {
        const val KEY_API_KEY = "ai_api_key"
        const val KEY_BASE_URL = "ai_base_url"
        const val KEY_HTML = "ai_base_html"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (ThemeMode.isLight(this)) setTheme(R.style.Theme_OpenHardwareLab_Day)
        super.onCreate(savedInstanceState)
        b = ActivityAiAssistantBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnAiClose.setOnClickListener { finish() }

        // ---- connection settings ----
        b.aiApiKey.setText(prefs.getString(KEY_API_KEY, ""))
        b.aiBaseUrl.setText(prefs.getString(KEY_BASE_URL, ""))
        b.aiHtml.setText(prefs.getString(KEY_HTML, DEFAULT_HTML))

        b.btnAiSave.setOnClickListener {
            prefs.edit()
                .putString(KEY_API_KEY, b.aiApiKey.text.toString().trim())
                .putString(KEY_BASE_URL, b.aiBaseUrl.text.toString().trim())
                .apply()
            b.aiStatus.text = "Saved. Key: ${if (b.aiApiKey.text.toString().trim().isNotEmpty()) "set" else "none"} • ${b.aiBaseUrl.text}"
        }
        b.btnAiClear.setOnClickListener {
            b.aiApiKey.setText("")
            b.aiBaseUrl.setText("")
            prefs.edit().remove(KEY_API_KEY).remove(KEY_BASE_URL).apply()
            b.aiStatus.text = "Cleared"
        }

        // ---- base HTML (open code) ----
        b.btnAiHtmlCopy.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ptilo-html", b.aiHtml.text.toString()))
            Toast.makeText(this, "HTML copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        b.btnAiHtmlOpen.setOnClickListener {
            val html = b.aiHtml.text.toString()
            val f = java.io.File(cacheDir, "ptilo_open_code.html")
            f.writeText(html)
            ExternalLinks.open(this, "file://" + f.absolutePath)
        }
        b.btnAiHtmlReset.setOnClickListener {
            b.aiHtml.setText(DEFAULT_HTML)
            prefs.edit().putString(KEY_HTML, DEFAULT_HTML).apply()
            Toast.makeText(this, "Reset to default HTML", Toast.LENGTH_SHORT).show()
        }

        renderStatus()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun renderStatus() {
        val key = (prefs.getString(KEY_API_KEY, "") ?: "").trim()
        val base = (prefs.getString(KEY_BASE_URL, "") ?: "").trim()
        b.aiStatus.text = when {
            key.isNotEmpty() && base.isNotEmpty() -> "Configured • $base"
            key.isNotEmpty() -> "API key set, no base URL"
            base.isNotEmpty() -> "Base URL set, no API key"
            else -> "Not configured • use the base HTML below"
        }
    }

    /** Minimal, valid, self-contained starting HTML — the "open code" anyone can edit. */
    private val DEFAULT_HTML = buildString {
        append("<!doctype html>\n")
        append("<html lang=\"en\">\n")
        append("<head>\n")
        append("  <meta charset=\"utf-8\">\n")
        append("  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        append("  <title>Ptilo — Open Code</title>\n")
        append("  <style>\n")
        append("    body { font-family: ui-sans-serif, system-ui, sans-serif; background: #0b0c10; color: #c8d6e5; padding: 16px; line-height: 1.5; }\n")
        append("    h1 { color: #7dd3fc; letter-spacing: 0.06em; }\n")
        append("    code { background: #111827; padding: 2px 6px; border-radius: 4px; }\n")
        append("  </style>\n")
        append("</head>\n")
        append("<body>\n")
        append("  <h1>Ptilo — Open Hardware Lab</h1>\n")
        append("  <p>Open Hardware Lab — Every phone is a laboratory.</p>\n")
        append("  <p>This is the <b>open code</b> base HTML. Edit it in the app, copy it, and open it in any browser.</p>\n")
        append("  <ul>\n")
        append("    <li><a href=\"https://en.wikipedia.org/wiki/Main_Page\">Wikipedia</a></li>\n")
        append("    <li><a href=\"https://arxiv.org\">arXiv</a></li>\n")
        append("    <li><a href=\"https://github.com/ImmortalBeggar/ptilo\">Ptilo on GitHub</a></li>\n")
        append("  </ul>\n")
        append("  <p style=\"color:#6b7280;font-size:12px\">MIT &bull; OHWL v2 &bull; Attribution: Gorky Abrol (ImmortalBeggar) and friends</p>\n")
        append("</body>\n")
        append("</html>\n")
    }
}
