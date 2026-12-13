package com.openhwlab.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.openhwlab.R
import com.openhwlab.core.ExternalLinks
import com.openhwlab.core.ThemeMode
import com.openhwlab.databinding.ActivitySciBrowserBinding

/**
 * A scoped, built-in scientific browser. It is a normal WebView so future wiki/sci
 * package pages work offline-ish via the normal web cache, but navigation stays inside
 * the app and everything else can be sent to the system browser.
 */
class SciBrowserActivity : AppCompatActivity() {

    private lateinit var b: ActivitySciBrowserBinding
    private val prefs by lazy { getSharedPreferences("ohl_prefs", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (ThemeMode.isLight(this)) setTheme(R.style.Theme_OpenHardwareLab_Day)
        super.onCreate(savedInstanceState)
        b = ActivitySciBrowserBinding.inflate(layoutInflater)
        setContentView(b.root)

        configureWebView()
        bindChips()
        bindControls()

        val start = prefs.getString(KEY_LAST, HOME) ?: HOME
        load(start)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        b.sciWeb.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))
        b.sciWeb.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            userAgentString = "$userAgentString PtiloSci/1.0"
        }
        b.sciWeb.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return false
                return if (u.scheme == "http" || u.scheme == "https") false else {
                    openExternal(u)
                    true
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null) {
                    b.sciUrl.setText(url)
                    prefs.edit().putString(KEY_LAST, url).apply()
                }
                b.sciProgress.visibility = View.GONE
            }
        }
        b.sciWeb.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                b.sciProgress.progress = newProgress
                b.sciProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }
    }

    private fun bindChips() {
        b.sciWiki.setOnClickListener { load("https://en.wikipedia.org/wiki/Main_Page") }
        b.sciArxiv.setOnClickListener { load("https://arxiv.org") }
        b.sciScholar.setOnClickListener { load("https://scholar.google.com") }
        b.sciPubMed.setOnClickListener { load("https://pubmed.ncbi.nlm.nih.gov") }
        b.sciNist.setOnClickListener { load("https://www.nist.gov") }
        b.sciOpenStax.setOnClickListener { load("https://openstax.org") }
    }

    private fun bindControls() {
        b.btnSciGo.setOnClickListener { load(resolve(b.sciUrl.text.toString())) }
        b.sciUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                load(resolve(b.sciUrl.text.toString())); true
            } else false
        }
        b.btnSciBack.setOnClickListener { if (b.sciWeb.canGoBack()) b.sciWeb.goBack() }
        b.btnSciForward.setOnClickListener { if (b.sciWeb.canGoForward()) b.sciWeb.goForward() }
        b.btnSciReload.setOnClickListener { b.sciWeb.reload() }
        b.btnSciExternal.setOnClickListener {
            val u = b.sciWeb.url ?: return@setOnClickListener
            openExternal(Uri.parse(u))
        }
    }

    /** Turn a bare term into a search, and a bare host into https://host. */
    private fun resolve(input: String): String {
        val t = input.trim()
        if (t.isEmpty()) return HOME
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        val hostLike = Regex("^[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(/.*)?$")
        if (hostLike.matches(t)) return "https://$t"
        return "https://duckduckgo.com/?q=" + Uri.encode(t)
    }

    private fun load(url: String) {
        b.sciUrl.clearFocus()
        b.sciProgress.visibility = View.VISIBLE
        b.sciWeb.loadUrl(url)
    }

    private fun openExternal(uri: Uri) {
        ExternalLinks.open(this, uri.toString())
    }

    override fun onBackPressed() {
        if (this::b.isInitialized && b.sciWeb.canGoBack()) b.sciWeb.goBack()
        else super.onBackPressed()
    }

    override fun onDestroy() {
        if (this::b.isInitialized) {
            b.sciWeb.stopLoading()
            b.sciWeb.destroy()
        }
        super.onDestroy()
    }

    private companion object {
        const val KEY_LAST = "sci_last_url"
        const val HOME = "https://en.wikipedia.org/wiki/Main_Page"
    }
}
