package com.openhwlab.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.openhwlab.BuildConfig
import com.openhwlab.R
import com.openhwlab.core.ExternalLinks
import com.openhwlab.core.NpuPacks
import com.openhwlab.core.ThemeMode
import com.openhwlab.databinding.ActivityAcceleratorsBinding
import com.openhwlab.modules.LiteRtBridge
import java.io.File
import java.util.concurrent.Executors

/**
 * ADVANCED → ACCELERATORS.
 *
 * One screen that answers the only questions a user actually has:
 *   - what SoC is this, and which delegate pack matches it?
 *   - how big is the download and what license covers it?
 *   - is it installed, where, and does a strict NPU probe really work?
 *   - how do I export a pack for a friend / import one for a legacy device?
 *
 * Every potentially slow action runs on a single worker thread; the UI only posts short
 * status updates. Nothing is downloaded or deleted without an explicit tap, except the
 * small Apache-2.0 packs when "auto-install open packs" is on.
 */
class AcceleratorsActivity : AppCompatActivity() {

    private lateinit var b: ActivityAcceleratorsBinding
    private val io = Executors.newSingleThreadExecutor()
    private var catalog: NpuPacks.Catalog? = null
    private var busy = false

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        b.accelHint.text = "Importing pack…"
        io.execute {
            val r = NpuPacks.importZip(this, uri)
            runOnUiThread {
                toast(r.message)
                b.accelHint.text = if (r.ok) "Imported. It is now available for LiteRT." else r.message
                refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (ThemeMode.isLight(this)) setTheme(R.style.Theme_OpenHardwareLab_Day)
        super.onCreate(savedInstanceState)
        b = ActivityAcceleratorsBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnAccelClose.setOnClickListener { finish() }
        b.btnAccelRefresh.setOnClickListener { loadCatalog(force = true) }
        b.btnAccelProbe.setOnClickListener { probeNpu() }
        b.btnAccelImport.setOnClickListener { importLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
        b.btnAccelClear.setOnClickListener { confirmClearCache() }
        b.accelAuto.isChecked = NpuPacks.autoOpen(this)
        b.accelAuto.setOnCheckedChangeListener { _, checked ->
            NpuPacks.setAutoOpen(this, checked)
            if (checked) autoInstallOpen()
        }

        renderHeader()
        loadCatalog(force = false)
        if (NpuPacks.autoOpen(this)) autoInstallOpen()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- header / diagnostics

    private fun renderHeader() {
        val dev = NpuPacks.device()
        val family = if (dev.is64) "64-bit" else "32-bit"
        b.accelDevice.text = "${dev.manufacturer} ${dev.model}".trim().ifBlank { "Android device" }
        b.accelSoc.text = buildString {
            append(dev.prettySoc.ifBlank { "unknown SoC" })
            append(" • ")
            append(dev.vendor.replaceFirstChar { it.uppercase() })
            if (dev.htp != null) append(" • HTP v${dev.htp} (best guess)")
            append(" • $family ${dev.abiFamily}")
        }
        val cat = catalog
        val active = cat?.let { NpuPacks.installedPackForDevice(this, it, dev) }
        b.accelNpu.text = if (active != null) {
            "NPU pack: ${active.id} installed • LiteRT will use it for delegate=npu"
        } else {
            "NPU pack: none • LiteRT falls back to GPU → CPU"
        }
        b.accelBytes.text = "installed ${mb(NpuPacks.installedBytes(this))} • downloads ${mb(NpuPacks.cacheBytes(this))} • " +
            "LiteRT 2.x ${if (android.os.Build.VERSION.SDK_INT >= 24) "available" else "needs API 24+"}"
        renderDiagnostics(cat)
    }

    private fun renderDiagnostics(cat: NpuPacks.Catalog?) {
        val dev = NpuPacks.device()
        val c = cat ?: catalog
        val active = c?.let { NpuPacks.installedPackForDevice(this, it, dev) }
        b.accelDiag.text = buildString {
            append("Ptilo ").append(BuildConfig.VERSION_NAME).append("  •  OHWL v2\n")
            append("device ").append(dev.prettySoc).append(" (").append(dev.vendor).append(")\n")
            append("platform ").append(dev.platform).append("  •  abi ").append(dev.abi).append("\n")
            append("catalog v").append(c?.version ?: "?").append("  •  ").append(c?.updated ?: "-")
            append("  •  ").append(if (c?.fromNetwork == true) "network" else "bundled/cache").append("\n")
            val ctx = this@AcceleratorsActivity
            append("delegates ").append(NpuPacks.delegatesRoot(ctx).absolutePath).append("\n")
            append("installed ").append(NpuPacks.installedPacks(ctx).joinToString(", ").ifBlank { "none" }).append("\n")
            append("active ").append(active?.id ?: "none").append("\n")
            append("cache ").append(mb(NpuPacks.cacheBytes(ctx))).append("  •  packs ").append(mb(NpuPacks.installedBytes(ctx)))
        }
    }

    private fun refresh() {
        renderHeader()
        renderPacks()
    }

    private fun loadCatalog(force: Boolean) {
        b.accelHint.text = if (force) "Refreshing catalog from the repository…" else "Loading delegate catalog…"
        io.execute {
            val c = NpuPacks.catalog(this, forceNetwork = force)
            runOnUiThread {
                catalog = c
                b.accelHint.text = if (c.packs.isEmpty()) "Catalog unavailable (offline?)"
                else "${c.packs.size} packs • v${c.version} • ${if (c.fromNetwork) "fetched from repository" else "bundled/cache"}"
                renderHeader()
                renderPacks()
            }
        }
    }

    // ---------------------------------------------------------------- pack list

    private fun renderPacks() {
        val cat = catalog ?: return
        val dev = NpuPacks.device()
        val all = NpuPacks.forDevice(cat, dev)
        val primary = all.filter { dev.vendor == "unknown" || it.vendor == dev.vendor }
        val other = all.filterNot { p -> primary.any { it.id == p.id } }

        b.accelPacks.removeAllViews()
        b.accelOther.removeAllViews()

        if (primary.isEmpty()) {
            b.accelPacks.addView(note(
                "No published NPU pack for ${dev.vendor} on ${dev.abiFamily}. " +
                    "GPU shader compute and CPU inference still work. You can IMPORT a pack " +
                    "donated by another user, or add one to delegate_catalog.json."
            ))
        }
        for (p in primary) {
            b.accelPacks.addView(packRow(p, recommended = p.id == primary.firstOrNull()?.id))
        }

        b.accelOtherTitle.visibility = if (other.isEmpty()) View.GONE else View.VISIBLE
        for (p in other) b.accelOther.addView(packRow(p, recommended = false))
    }

    private fun packRow(pack: NpuPacks.Pack, recommended: Boolean): View {
        val installed = NpuPacks.isInstalled(this, pack.id)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@AcceleratorsActivity, R.drawable.bg_card)
            setPadding(dp(13), dp(12), dp(13), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val title = TextView(this).apply {
            text = pack.title + if (recommended) "  •  RECOMMENDED" else ""
            setTextColor(ContextCompat.getColor(this@AcceleratorsActivity, if (recommended) R.color.accent else R.color.text))
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        card.addView(title)

        val meta = TextView(this).apply {
            text = "${pack.short} • ${fmtMb(pack.downloadMb)} download • ~${fmtMb(pack.installedMb)} installed • " +
                if (pack.open) "OPEN / Apache-2.0" else "PROPRIETARY"
            setTextColor(ContextCompat.getColor(this@AcceleratorsActivity, R.color.text_dim))
            textSize = 10f
            setPadding(0, dp(3), 0, 0)
        }
        card.addView(meta)

        val status = TextView(this).apply {
            text = if (installed) {
                "installed • ${packBytes(pack.id)} • ${packDir(pack.id)}"
            } else if (!pack.open) {
                "not installed • requires a tap and license acknowledgement"
            } else {
                "not installed • eligible for automatic install"
            }
            setTextColor(ContextCompat.getColor(this@AcceleratorsActivity, if (installed) R.color.ok else R.color.text_dim))
            textSize = 10f
            setPadding(0, dp(5), 0, dp(6))
        }
        card.addView(status)

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this@AcceleratorsActivity, R.color.accent)
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)
            ).apply { bottomMargin = dp(6) }
        }
        card.addView(progress)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        fun actionButton(label: String, primaryColor: Boolean, onClick: () -> Unit): Button =
            Button(this).apply {
                text = label
                isAllCaps = true
                textSize = 10f
                minWidth = 0
                minHeight = 0
                setPadding(dp(6), dp(8), dp(6), dp(8))
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@AcceleratorsActivity,
                        if (primaryColor) R.color.accent_dim else R.color.bg_card_2
                    )
                )
                setTextColor(ContextCompat.getColor(this@AcceleratorsActivity, R.color.text))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(6) }
                setOnClickListener { onClick() }
            }

        if (installed) {
            row.addView(actionButton("REMOVE", false) { confirmRemove(pack) })
            row.addView(actionButton("EXPORT ZIP", true) { exportPack(pack) })
        } else {
            row.addView(actionButton("INSTALL", true) { confirmInstall(pack) })
            row.addView(actionButton("DETAILS", false) { showDetails(pack) })
        }
        card.addView(row)

        card.setOnClickListener { showDetails(pack) }
        return card
    }

    // ---------------------------------------------------------------- actions

    private fun confirmInstall(pack: NpuPacks.Pack) {
        if (busy) { toast("Another action is running"); return }
        if (!pack.open) {
            AlertDialog.Builder(this)
                .setTitle(pack.title)
                .setMessage(
                    "${pack.notes}\n\n" +
                        "Download ${fmtMb(pack.downloadMb)} MB from the official vendor host?\n" +
                        "Installed size ~${fmtMb(pack.installedMb)}.\n\n" +
                        "License: ${pack.license}\nPtilo does not mirror or redistribute this binary."
                )
                .setPositiveButton("AGREE & INSTALL") { _, _ -> startInstall(pack) }
                .setNeutralButton("VIEW LICENSE") { _, _ -> openUrl(pack.licenseUrl) }
                .setNegativeButton("Cancel", null)
                .show()
        } else if (pack.downloadMb > 5.0) {
            AlertDialog.Builder(this)
                .setTitle("Install ${pack.title}?")
                .setMessage("Download ${fmtMb(pack.downloadMb)} MB and install ~${fmtMb(pack.installedMb)} into app storage.")
                .setPositiveButton("INSTALL") { _, _ -> startInstall(pack) }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            startInstall(pack)
        }
    }

    private fun startInstall(pack: NpuPacks.Pack) {
        if (busy) { toast("Another action is running"); return }
        busy = true
        b.accelHint.text = "Installing ${pack.id}…"
        io.execute {
            var lastPct = -1
            val r = NpuPacks.install(this, pack) { status, pct ->
                if (pct < 0 || pct == 100 || pct - lastPct >= 2) {
                    lastPct = pct
                    runOnUiThread { b.accelHint.text = "$status • $pct%" }
                }
            }
            runOnUiThread {
                busy = false
                b.accelHint.text = r.message
                toast(r.message)
                renderHeader()
                renderPacks()
            }
        }
    }

    private fun confirmRemove(pack: NpuPacks.Pack) {
        AlertDialog.Builder(this)
            .setTitle("Remove ${pack.id}?")
            .setMessage("Deletes the installed .so files. LiteRT will fall back to GPU/CPU. " +
                "The download cache is kept, so reinstalling is fast.")
            .setPositiveButton("REMOVE") { _, _ ->
                val r = NpuPacks.remove(this, pack.id)
                toast(r.message)
                renderHeader()
                renderPacks()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportPack(pack: NpuPacks.Pack) {
        b.accelHint.text = "Packaging ${pack.id}…"
        io.execute {
            val f = NpuPacks.exportZip(this, pack.id)
            runOnUiThread {
                if (f == null) {
                    b.accelHint.text = "Export failed"
                    toast("Export failed")
                } else {
                    share(f)
                }
            }
        }
    }

    private fun share(f: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Export delegate pack"))
        }.onFailure { toast("No app can share the zip: ${it.message}") }
    }

    private fun confirmClearCache() {
        AlertDialog.Builder(this)
            .setTitle("Clear download cache?")
            .setMessage("Removes downloaded archives (${mb(NpuPacks.cacheBytes(this))}). Installed packs stay usable; " +
                "reinstalling or switching HTP version will download again.")
            .setPositiveButton("CLEAR") { _, _ ->
                val r = NpuPacks.clearCache(this)
                toast(r.message)
                renderHeader()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDetails(pack: NpuPacks.Pack) {
        AlertDialog.Builder(this)
            .setTitle(pack.title)
            .setMessage(
                "${pack.short}\n\n${pack.notes}\n\n" +
                    "Download: ${fmtMb(pack.downloadMb)} MB\n" +
                    "Installed: ~${fmtMb(pack.installedMb)} MB\n" +
                    "ABI: ${pack.abi}\n" +
                    (pack.htp?.let { "HTP: v$it\n" } ?: "") +
                    "License: ${pack.license}\n\n" +
                    "Artifacts are fetched from the official host and checked against a pinned SHA-256."
            )
            .setPositiveButton("Close", null)
            .setNeutralButton("LICENSE") { _, _ -> openUrl(pack.licenseUrl) }
            .show()
    }

    private fun autoInstallOpen() {
        if (busy) return
        io.execute {
            val done = NpuPacks.autoInstallOpen(this)
            if (done.isNotEmpty()) {
                runOnUiThread {
                    b.accelHint.text = if (done.any { it.startsWith("arm32") }) done.first() else "auto-installed: ${done.joinToString(", ")}"
                    renderHeader()
                    renderPacks()
                }
            }
        }
    }

    private fun probeNpu() {
        if (busy) { toast("Another action is running"); return }
        val dev = NpuPacks.device()
        val cat = catalog ?: NpuPacks.catalog(this, allowNetwork = false)
        val lib = NpuPacks.installedPackForDevice(this, cat, dev)?.let { NpuPacks.installDir(this, it.id) }
        if (lib == null) {
            AlertDialog.Builder(this)
                .setTitle("No NPU pack installed")
                .setMessage(
                    "NPU inference needs a vendor delegate pack for ${dev.prettySoc} (${dev.vendor}). " +
                        "Install the recommended pack above, then probe again.\n\n" +
                        "Without a pack the app still uses LiteRT GPU (OpenCL/OpenGL) and CPU/XNNPACK."
                )
                .setPositiveButton("OK", null)
                .show()
            return
        }
        busy = true
        b.accelHint.text = "Running strict NPU probe (no CPU fallback)…"
        io.execute {
            val model = File(getExternalFilesDir(null), "OpenHwLab/models/add.tflite")
            if (!model.isFile) {
                model.parentFile?.mkdirs()
                runCatching {
                    assets.open("add.tflite").use { input -> model.outputStream().use { input.copyTo(it) } }
                }
            }
            val r = if (model.isFile) LiteRtBridge().probeNpu(this, model, lib)
            else com.openhwlab.modules.LiteRtBridge.Result(
                FloatArray(0), IntArray(0), IntArray(0), 0.0, 0.0, 0.0, 0, "-", "cannot seed add.tflite"
            )
            runOnUiThread {
                busy = false
                b.accelHint.text = if (r.error == null) "NPU probe succeeded • ${r.delegate}" else "NPU probe failed • ${r.error}"
                AlertDialog.Builder(this)
                    .setTitle(if (r.error == null) "NPU probe: success" else "NPU probe: failed")
                    .setMessage(
                        "Pack: ${lib.name}\n" +
                            "Delegate: ${r.delegate}\n" +
                            "Mean: ${"%.2f".format(r.meanMs)} ms\n" +
                            (r.error?.let { "\nError: $it" } ?: "") +
                            "\n\nThis probe disables CPU fallback, so a success means the downloaded " +
                            "dispatch/compiler plugin and vendor runtime really initialised. " +
                            "A tiny add model can still be rejected by a vendor compiler; try a real " +
                            "quantized model from models/ or another HTP version."
                    )
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun packDir(id: String): String = NpuPacks.installDir(this, id).absolutePath

    private fun packBytes(id: String): String {
        val d = NpuPacks.installDir(this, id)
        val n = d.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
        return mb(n)
    }

    private fun mb(bytes: Long): String = when {
        bytes <= 0 -> "0 MB"
        bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }

    private fun fmtMb(v: Double): String =
        if (v < 1.0) "${"%.0f".format(v * 1000)} KB" else "${"%.1f".format(v)} MB"

    private fun note(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@AcceleratorsActivity, R.color.text_dim))
        textSize = 11f
        setPadding(dp(4), dp(8), dp(4), dp(4))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun openUrl(url: String) {
        if (url.isBlank()) return
        ExternalLinks.open(this, url)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
