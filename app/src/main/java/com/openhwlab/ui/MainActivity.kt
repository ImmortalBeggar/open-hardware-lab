package com.openhwlab.ui

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.openhwlab.BuildConfig
import com.openhwlab.R
import com.openhwlab.core.AccessControl
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ThemeMode
import com.openhwlab.core.CloudDrive
import com.openhwlab.core.CloudShell
import com.openhwlab.core.GoogleAuth
import com.openhwlab.core.PresetStore
import com.openhwlab.core.ViewProfile
import com.openhwlab.core.DontPanicController
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.LabRecorder
import com.openhwlab.core.ExternalLinks
import com.openhwlab.core.MiaSettings
import com.openhwlab.core.ModuleRegistry
import com.openhwlab.core.NpuPacks
import com.openhwlab.core.OhlLog
import com.openhwlab.core.OpenHwLabService
import com.openhwlab.core.ThermalStatusName
import com.openhwlab.core.TokenStore
import com.openhwlab.core.TouchBridge
import com.openhwlab.core.UpdateManager
import com.openhwlab.databinding.ActivityMainBinding
import com.openhwlab.modules.DynamicSensorRegistrar
import com.openhwlab.modules.SystemModuleRegistrar
import com.openhwlab.modules.ComputeRegistrar
import com.openhwlab.modules.HardwareIoRegistrar
import com.openhwlab.modules.RadioRegistrar
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val ui = Handler(Looper.getMainLooper())
    /** X position where the current drawer drag gesture started. */
    private var dragStartX = 0f
    /** Threshold (px) for dragging the panel leftwards to close the drawer. */
    private val drawerCloseThresholdPx: Int
        get() = (24 * resources.displayMetrics.density).toInt()
    private val prefs by lazy { getSharedPreferences("ohl_prefs", Context.MODE_PRIVATE) }
    private val ticker = object : Runnable {
        override fun run() {
            // Never let one misbehaving module take the whole UI down.
            runCatching {
                refreshHeader()
                refreshModuleValues()
                if (b.panelDevice.visibility == View.VISIBLE) refreshAccessStatus()
                if (b.panelLab.visibility == View.VISIBLE) updateLab()
                if (b.panelLogs.visibility == View.VISIBLE) renderLogs()
            }
            ui.postDelayed(this, 1000)
        }
    }
    private var built = false
    private var moduleQuery = ""

    /** Pick any file/script from storage and upload it to the linked Drive account. */
    private val pickUpload = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        if (!CloudDrive.isLinked(this)) { toast("Link Google Drive first"); return@registerForActivityResult }
        toast("Uploading selected file...")
        Thread {
            val name = queryDisplayName(uri) ?: "upload.bin"
            val tmp = java.io.File(cacheDir, name)
            runCatching {
                contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            }
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val r = CloudDrive.upload(this, tmp, mime)
            runOnUiThread {
                toast(if (r.ok) "Uploaded: ${r.name}" else "Upload failed: ${r.error}")
            }
        }.start()
    }
    private enum class Tab { DEVICE, MODULES, COMPUTE, LAB, LOGS }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashLogger()
        if (ThemeMode.isLight(this)) setTheme(R.style.Theme_OpenHardwareLab_Day)
        super.onCreate(savedInstanceState)
        AppCtx.init(applicationContext)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        applyStatusBarInset()

        ensureModulesRegistered()
        // Create + publish the token as soon as the app is opened, so any shell can connect
        // without needing to start the service first.
        TokenStore.writeToDownloads(applicationContext, TokenStore.token(applicationContext))
        bindTabs()
        bindActions()
        requestNeededPermissions()
        renderScan()
        renderToken()
        selectTab(Tab.DEVICE)
        bindUpdateCard()
        bindAccessCard()
        bindPresets()
        bindDrawer()
        // Self-load the small Apache-2.0 NPU packs for this SoC (never proprietary ones).
        Thread {
            runCatching {
                val done = NpuPacks.autoInstallOpen(applicationContext)
                if (done.isNotEmpty()) OhlLog.i("npu", "auto-install: ${done.joinToString(", ")}")
            }
        }.start()
        val lastPreset = PresetStore.last(this)
        if (lastPreset != null && PresetStore.list(this).contains(lastPreset)) {
            applyPreset(lastPreset)
        }
        // Build the long module list after the first frame is drawn: startup stays instant.
        b.root.post { runCatching { buildModuleList() } }
    }

    /**
     * No adb here, so persist any crash to Downloads/ohl_crash.txt (readable from any shell)
     * before the process dies. Also logs to logcat when a debugger is attached.
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
                val body = buildString {
                    append("Open Hardware Lab ").append(com.openhwlab.BuildConfig.VERSION_NAME)
                    append(" crash @ ").append(stamp).append('\n')
                    append("thread: ").append(t.name).append('\n')
                    append("device: ").append(android.os.Build.MODEL)
                    append(" / Android ").append(android.os.Build.VERSION.SDK_INT).append('\n')
                    append('\n').append(sw.toString())
                }
                TokenStore.writeTextToDownloads(applicationContext, "ohl_crash.txt", body)
            }
            previous?.uncaughtException(t, e)
        }
    }

    override fun onResume() {
        super.onResume()
        // If permissions were granted after the service started, upgrade its type mask now
        // while the app is visible (required for camera/mic from the background).
        if (OpenHwLabService.running) OpenHwLabService.refreshForegroundTypes(this)
        ui.post(ticker)
        runCatching { renderAccelStatus() }
        runCatching { renderMiaStatus() }
        // 6 h update auto-check: when you come back to the app, check GitHub once.
        if (UpdateManager.shouldAutoCheck(this)) {
            ui.postDelayed({ checkForUpdates(manual = false) }, 1500)
        }
    }
    override fun onPause() { super.onPause(); ui.removeCallbacks(ticker) }

    private fun ensureModulesRegistered() {
        SystemModuleRegistrar.registerAll()
        ComputeRegistrar.registerAll()
        RadioRegistrar.registerAll()
        HardwareIoRegistrar.registerAll()
        DynamicSensorRegistrar.registerAll(applicationContext)
    }

    /* ---------------- tabs ---------------- */

    private fun bindTabs() {
        b.tabDevice.setOnClickListener { selectTab(Tab.DEVICE) }
        b.tabModules.setOnClickListener { selectTab(Tab.MODULES) }
        b.tabCompute.setOnClickListener { selectTab(Tab.COMPUTE) }
        b.tabLab.setOnClickListener { selectTab(Tab.LAB) }
        b.tabLogs.setOnClickListener { selectTab(Tab.LOGS) }
    }

    private var currentTab = Tab.DEVICE

    private fun selectTab(t: Tab) {
        if (t == Tab.DEVICE) runCatching { renderAccessCard() }
        currentTab = t
        b.panelDevice.visibility = if (t == Tab.DEVICE) View.VISIBLE else View.GONE
        b.panelModules.visibility = if (t == Tab.MODULES) View.VISIBLE else View.GONE
        b.panelCompute.visibility = if (t == Tab.COMPUTE) View.VISIBLE else View.GONE
        b.panelLab.visibility = if (t == Tab.LAB) View.VISIBLE else View.GONE
        b.panelLogs.visibility = if (t == Tab.LOGS) View.VISIBLE else View.GONE
        val tabs = mapOf(
            Tab.DEVICE to b.tabDevice, Tab.MODULES to b.tabModules,
            Tab.COMPUTE to b.tabCompute, Tab.LAB to b.tabLab, Tab.LOGS to b.tabLogs
        )
        tabs.forEach { (key, view) ->
            val on = key == t
            view.setTextColor(ContextCompat.getColor(this, if (on) R.color.accent else R.color.text_dim))
            view.background = if (on) ContextCompat.getDrawable(this, R.drawable.tab_indicator) else null
        }
        if (t == Tab.LOGS) renderLogs()
        if (t == Tab.COMPUTE) refreshComputeInfo()
        if (t == Tab.LAB) updateLab()
    }

    /* ---------------- actions ---------------- */

    private fun bindActions() {
        b.btnStart.setOnClickListener {
            ensureModulesRegistered()
            OpenHwLabService.start(this, bootDefaults = false)
            log("Service start requested")
            ui.postDelayed({
                refreshHeader()
                renderToken()
                Toast.makeText(this, if (OpenHwLabService.running) "Daemon running" else "Check notification / permissions", Toast.LENGTH_SHORT).show()
            }, 900)
        }
        b.btnStop.setOnClickListener {
            OpenHwLabService.stop(this)
            log("Service stop requested")
        }
        b.btnDefaults.setOnClickListener {
            OpenHwLabService.applyDefaults(this)
            log("Safe defaults requested")
            ui.postDelayed({
                runCatching { refreshHeader(); buildModuleList() }
                toast("Safe defaults applied")
            }, 700)
        }
        b.btnDisableAll.setOnClickListener {
            ModuleRegistry.disableAllImmediate()
            buildModuleList(); log("All modules disabled")
        }
        b.btnPanic.setOnClickListener {
            DontPanicController.triggerDontPanic()
            log("DON'T PANIC")
            buildModuleList()
        }
        b.btnResetPanic.setOnClickListener {
            DontPanicController.resetPanicState()
            log("Panic reset")
            buildModuleList()
        }
        b.btnCopyCmd.setOnClickListener { copy("ohl", b.termuxCmd.text.toString()) }
        b.tokenText.setOnLongClickListener {
            copy("ohl-token", TokenStore.token(applicationContext)); true
        }
        // long-press the service row to force a token refresh
        b.socketStatus.setOnLongClickListener {
            val t = TokenStore.regenerate(this)
            renderToken()
            toast("New token published; re-run: python3 ~/ohl.py up")
            true
        }

        b.btnCpuInfo.setOnClickListener { compute(0x01, "info", b.cpuInfo) }
        b.btnCpuBench.setOnClickListener { compute(0x01, "bench 300", b.cpuInfo) }
        b.btnCpuWave.setOnClickListener { compute(0x01, "wave 256 120", b.cpuInfo) }
        b.btnCpuHash.setOnClickListener { compute(0x01, "hash 2048", b.cpuInfo) }

        b.btnGpuInfo.setOnClickListener { compute(0x02, "info", b.gpuInfo) }
        b.btnGpuBench.setOnClickListener { compute(0x02, "bench 1024 256", b.gpuInfo) }
        b.btnGpuHeat.setOnClickListener { compute(0x02, "heat 128", b.gpuInfo) }

        b.btnNpuInfo.setOnClickListener { compute(0x03, "info", b.npuInfo) }
        b.btnNpuConv.setOnClickListener { compute(0x03, "conv 128", b.npuInfo) }

        b.btnAudioInfo.setOnClickListener { compute(0x0A, "info", b.audioInfo) }
        b.btnAudioRms.setOnClickListener { compute(0x0A, "rms 500", b.audioInfo) }
        b.btnAudioFft.setOnClickListener { compute(0x0A, "fft 500", b.audioInfo) }
        b.btnAudioTone.setOnClickListener { compute(0x0A, "tone 1000 400", b.audioInfo) }
        b.btnAudioUltrasonic.setOnClickListener { compute(0x0A, "chirp 18000 22000 700", b.audioInfo) }

        b.btnLitertInfo.setOnClickListener { compute(0x11, "info", b.litertInfo) }
        b.btnLitertRun.setOnClickListener { compute(0x11, "run add.tflite 1,2,3,4", b.litertInfo) }
        b.btnLitertBench.setOnClickListener { compute(0x11, "bench add.tflite 20", b.litertInfo) }
        b.btnLitertList.setOnClickListener { compute(0x11, "list", b.litertInfo) }
        b.btnLitertGpu.setOnClickListener { compute(0x11, "delegate gpu", b.litertInfo) }
        b.btnLitertNnapi.setOnClickListener { compute(0x11, "delegate nnapi", b.litertInfo) }

        b.btnExpStart.setOnClickListener { startExperiment() }
        b.btnExpStop.setOnClickListener {
            LabRecorder.stop()
            updateLab()
        }
        b.btnSparkPrev.setOnClickListener { stepSpark(-1) }
        b.btnSparkNext.setOnClickListener { stepSpark(1) }

        b.btnShowLicense.setOnClickListener { showLicense() }
        b.btnCopyLicense.setOnClickListener { copy("MIT License", MIT_LICENSE) }
        b.btnOpenHelp.setOnClickListener { showHelp() }

        b.btnTouchService.setOnClickListener {
            val ctx = this
            if (TouchBridge.accessibilityEnabled(ctx)) {
                toast("Already enabled — toggle it in Settings if it is not connecting")
            }
            TouchBridge.launchAccessibilitySettings(ctx)
        }
        b.btnTouchCapture.setOnClickListener {
            when (val rc = TouchBridge.startCapture(30)) {
                0 -> {
                    toast("Capturing touch for 30s (touches are not delivered meanwhile)")
                    OhlLog.i("ui", "touch capture on for 30s")
                }
                -1 -> {
                    toast("Enable the accessibility service first")
                    TouchBridge.launchAccessibilitySettings(this)
                }
                -2 -> toast("Raw touch capture needs Android 12+")
                else -> toast("Capture failed: ${TouchBridge.error() ?: "code $rc"}")
            }
            renderTouch()
        }
        b.btnTouchStop.setOnClickListener {
            TouchBridge.stopCapture()
            toast("Touch capture stopped")
            renderTouch()
        }

        b.btnLogRefresh.setOnClickListener { renderLogs() }
        b.btnLogClear.setOnClickListener { OhlLog.clear(); renderLogs() }

        b.moduleSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                moduleQuery = s?.toString().orEmpty()
                buildModuleList()
            }
        })
        b.btnEnableAllSensors.setOnClickListener {
            setAllSensors(enable = true, maxRate = false)
        }
        b.btnMaxRateAll.setOnClickListener {
            setAllSensors(enable = true, maxRate = true)
        }
        b.btnDisableAllSensors.setOnClickListener {
            setAllSensors(enable = false, maxRate = false)
        }
    }

    /** Enable a compute module (if needed), run a command on a worker thread, show the result. */
    private fun compute(modId: Byte, command: String, target: TextView) {
        ensureModulesRegistered()
        if (!OpenHwLabService.running) OpenHwLabService.start(this)
        val mod = ModuleRegistry.get(modId)
        if (mod == null) { toast("module missing"); return }
        if (!mod.isEnabled) {
            val rc = ModuleRegistry.setModuleState(modId, true, exposeTermux = true)
            if (rc != 0 && rc != -5) { toast("enable failed ($rc): ${mod.lastError}"); return }
        }
        target.text = "running: $command …"
        Thread({
            val out = try {
                if (!OpenHwLabService.running) {
                    "daemon not running yet — start the service first"
                } else {
                    mod.execute(command.toByteArray()).toString(Charsets.UTF_8)
                }
            } catch (t: Throwable) {
                "error: ${t.message}"
            }
            ui.post {
                target.text = out
                b.computeOut.text = out
            }
        }, "ohl-ui-compute").start()
    }

    private fun refreshComputeInfo() {
        // GPU info can create an EGL context and LiteRT lists files: keep it off the UI thread.
        val targets: List<Pair<Byte, TextView>> = listOf(
            Pair(0x01.toByte(), b.cpuInfo),
            Pair(0x02.toByte(), b.gpuInfo),
            Pair(0x03.toByte(), b.npuInfo),
            Pair(0x0A.toByte(), b.audioInfo),
            Pair(0x11.toByte(), b.litertInfo),
        )
        for ((_, tv) in targets) tv.text = "…"
        Thread({
            val out = targets.map { (id, _) ->
                val m = ModuleRegistry.get(id)
                if (m?.isEnabled == true) safeExec(m, "info") else "disabled • tap INFO to enable"
            }
            ui.post {
                for (i in targets.indices) targets[i].second.text = out[i]
            }
        }, "ohl-ui-computeinfo").start()
    }

    private var labIndex = 0
    private var labModuleId = -1

    private fun candidateModules(): List<com.openhwlab.core.HardwareModule> =
        ModuleRegistry.all().filter { it.isEnabled && it.category == "Sensor" }
            .ifEmpty { ModuleRegistry.all().filter { it.isEnabled } }

    /** Refresh the LAB tab: recorder state + a new sparkline sample. Runs at 1 Hz. */
    private fun updateLab() {
        val running = LabRecorder.running
        b.btnExpStart.isEnabled = !running
        b.btnExpStop.isEnabled = running
        b.expStatus.text = LabRecorder.status
        val candidates = candidateModules()
        if (candidates.isEmpty()) {
            b.sparkModuleLabel.text = "no enabled modules"
            b.sparkValue.text = "enable a module on the MODULES tab first"
            return
        }
        if (labIndex !in candidates.indices) labIndex = 0
        val m = candidates[labIndex]
        if (m.id.toInt() != labModuleId) {
            labModuleId = m.id.toInt()
            b.sparkline.clear()
        }
        b.sparkModuleLabel.text = "0x%02X  %s".format(m.id.toInt() and 0xFF, m.displayName)
        val v = runCatching { m.snapshot() }.getOrDefault(FloatArray(0))
        if (v.isNotEmpty()) {
            b.sparkline.push(v)
            b.sparkValue.text = formatValues(v)
        }
    }

    private fun stepSpark(delta: Int) {
        val n = candidateModules().size
        if (n == 0) return
        labIndex = ((labIndex + delta) % n + n) % n
        labModuleId = -1
        updateLab()
    }

    private fun startExperiment() {
        if (ModuleRegistry.enabledCount() == 0) {
            toast("Enable at least one module first")
            return
        }
        val secs = b.expSeconds.text.toString().trim().toIntOrNull() ?: 10
        val hz = b.expRate.text.toString().trim().toIntOrNull() ?: 10
        val err = LabRecorder.start(this, secs, hz)
        if (err != null) {
            toast(err)
        } else {
            b.sparkline.clear()
            toast("Recording ${secs}s at ${hz} Hz")
        }
        updateLab()
    }

    private fun safeExec(m: com.openhwlab.core.HardwareModule, cmd: String): String =
        runCatching { m.execute(cmd.toByteArray()).toString(Charsets.UTF_8) }
            .getOrElse { "err: ${it.message}" }

    /** fitsSystemWindows handles API 35+ edge-to-edge; add manual padding below that. */
    private fun applyStatusBarInset() {
        if (Build.VERSION.SDK_INT >= 30) return // window insets handled by fitsSystemWindows
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val h = if (id > 0) resources.getDimensionPixelSize(id) else 0
        if (h > 0) {
            b.root.setPadding(b.root.paddingLeft, h, b.root.paddingRight, b.root.paddingBottom)
        }
    }

    /* ---------------- panels ---------------- */

    private fun renderScan() {
        try {
            val s = ElasticHardwareProbe.scan(applicationContext)
            b.deviceTitle.text = s.optString("deviceModel")
            b.deviceMeta.text = "Android ${s.optInt("sdkInt")} • RAM ${s.optLong("availRamMb")}MB free / " +
                "${s.optLong("totalRamMb")}MB • ${s.optInt("sensorCount")} sensors • " +
                (s.optJSONArray("abis")?.let { a -> (0 until a.length()).joinToString(",") { a.getString(it) } } ?: "?")
            b.tierText.text = s.optString("tier")
            val caps = s.optJSONObject("capabilities") ?: JSONObject()
            val keys = listOf("lowRam", "gps", "wifi", "ble", "nfc", "usbHost", "camera", "flash", "microphone", "barometer")
            val on = keys.filter { caps.optBoolean(it, false) }.joinToString(" • ")
            b.capsText.text = "Capabilities: ${on.ifEmpty { "basic" }}"
            b.subtitleText.text = "Sensor + compute daemon • ${s.optString("tierId").replace("TIER_", "T")}"
        } catch (t: Throwable) {
            b.deviceMeta.text = "Scan failed: ${t.message}"
        }
    }

    private fun renderToken() {
        val token = TokenStore.token(applicationContext)
        b.tokenText.text = "token: $token"
        b.socketStatus.text = "127.0.0.1:${TokenStore.DEFAULT_PORT} • peer: ${OpenHwLabService.lastClient}"
        b.termuxCmd.text = "python3 ~/ohl.py up"
    }

    private fun buildModuleList() {
        val c = b.modulesContainer
        c.removeAllViews()
        val query = moduleQuery.trim().lowercase()
        val mods = ModuleRegistry.all()
            .filter { m ->
                query.isEmpty() || m.key.lowercase().contains(query) ||
                    m.displayName.lowercase().contains(query) ||
                    m.category.lowercase().contains(query) ||
                    m.description.lowercase().contains(query)
            }
            .sortedWith(compareBy({ it.category }, { it.displayName }))
        val inflater = layoutInflater
        var lastCategory: String? = null
        var shown = 0
        for (m in mods) {
            if (m.category != lastCategory) {
                lastCategory = m.category
                val header = inflater.inflate(R.layout.item_category, c, false) as TextView
                header.text = m.category.uppercase() + "  •  " +
                    ModuleRegistry.all().count { it.category == m.category } + " module" +
                    if (ModuleRegistry.all().count { it.category == m.category } == 1) "" else "s"
                c.addView(header)
            }
            val row = inflater.inflate(R.layout.item_module, c, false)
            val name = row.findViewById<TextView>(R.id.moduleName)
            val meta = row.findViewById<TextView>(R.id.moduleMeta)
            val values = row.findViewById<TextView>(R.id.moduleValues)
            val sw = row.findViewById<SwitchCompat>(R.id.moduleSwitch)
            val supported = runCatching { m.isSupported(applicationContext) }.getOrDefault(false)
            name.text = m.displayName
            meta.text = "0x%02X • %s • %s%s".format(
                m.id.toInt() and 0xFF, m.key, m.category, if (supported) "" else " • NOT SUPPORTED"
            )
            // snapshot() is non-blocking, but still never snapshot a disabled module here.
            val initial = if (m.isEnabled) {
                runCatching { m.snapshot() }.getOrDefault(FloatArray(0))
            } else FloatArray(0)
            values.text = if (initial.isEmpty()) "-" else formatValues(initial)

            bindRateRow(row, m)
            bindDelayRow(row, m)

            sw.setOnCheckedChangeListener(null)
            sw.isChecked = m.isEnabled
            sw.isEnabled = supported
            sw.setOnCheckedChangeListener { _, on ->
                if (on && !OpenHwLabService.running) OpenHwLabService.start(this)
                val rc = ModuleRegistry.setModuleState(m.id, on, exposeTermux = true)
                if (rc != 0) {
                    toast("Cannot ${if (on) "enable" else "disable"} ${m.key}: ${m.lastError ?: "code $rc"}")
                    sw.isChecked = m.isEnabled
                }
                val now = runCatching { m.snapshot() }.getOrDefault(FloatArray(0))
                values.text = if (now.isEmpty()) "-" else formatValues(now)
            }
            row.tag = m.key
            c.addView(row)
            shown++
        }
        if (shown == 0) {
            val empty = TextView(this).apply {
                text = "no modules match \"${b.moduleSearch.text}\""
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
                textSize = 12f
                setPadding(0, 24, 0, 0)
            }
            c.addView(empty)
        }
        built = true
        b.moduleSummary.text = "$shown of ${ModuleRegistry.all().size} modules • " +
            "${ModuleRegistry.enabledCount()} enabled • panicked=${DontPanicController.isPanicked.get()}"
    }

    /* ---------------- access / consent ---------------- */

    private fun bindAccessCard() {
        renderAccessCard()
        b.btnAccessAsk.setOnClickListener { setAccessMode(AccessControl.MODE_ASK) }
        b.btnAccessAllow.setOnClickListener { setAccessMode(AccessControl.MODE_ALLOW) }
        b.btnAccessDeny.setOnClickListener { setAccessMode(AccessControl.MODE_DENY) }
        b.btnAccessClear.setOnClickListener {
            if (AccessControl.rules(this).isEmpty()) {
                toast("No saved clients")
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Clear client rules?")
                    .setMessage("Every app or shell will have to ask again.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Clear") { _, _ ->
                        AccessControl.clearAll(this)
                        renderAccessCard()
                        toast("Client rules cleared")
                    }
                    .show()
            }
        }
    }

    private fun setAccessMode(mode: String) {
        AccessControl.setMode(this, mode)
        renderAccessCard()
        toast("Access mode: ${mode.uppercase()}")
    }

    private var accessSignature = ""

    /** Cheap refresh for the ticker: rebuild only when something actually changed. */
    private fun refreshAccessStatus() {
        val sig = "${AccessControl.mode(this)}|${AccessControl.rules(this)}|" +
            "${AccessControl.activeSessionLabels()}|${AccessControl.pendingCount()}"
        if (sig != accessSignature) renderAccessCard()
    }

    private fun renderAccessCard() {
        val mode = AccessControl.mode(this)
        val rules = AccessControl.rules(this)
        val sessions = AccessControl.activeSessions()
        val pending = AccessControl.pendingCount()
        accessSignature = "$mode|$rules|${sessions.keys}|$pending"

        val sb = StringBuilder("mode: ${mode.uppercase()}")
        sb.append(" • ${rules.size} saved client").append(if (rules.size == 1) "" else "s")
        if (sessions.isNotEmpty()) sb.append(" • ${sessions.size} temporary")
        if (pending > 0) sb.append(" • $pending waiting for you")
        b.accessStatus.text = sb.toString()

        b.btnAccessAsk.alpha = if (mode == AccessControl.MODE_ASK) 1f else 0.45f
        b.btnAccessAllow.alpha = if (mode == AccessControl.MODE_ALLOW) 1f else 0.45f
        b.btnAccessDeny.alpha = if (mode == AccessControl.MODE_DENY) 1f else 0.45f

        b.accessRules.removeAllViews()
        b.accessEmpty.visibility = if (rules.isEmpty()) View.VISIBLE else View.GONE
        val dim = ContextCompat.getColor(this, R.color.text_dim)
        val accent = ContextCompat.getColor(this, R.color.accent)
        val textColor = ContextCompat.getColor(this, R.color.text)

        for ((label, decision) in rules) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val name = TextView(this).apply {
                text = "$label  ${if (decision == "allow") "always allowed" else "blocked"}"
                setTextColor(if (decision == "allow") textColor else dim)
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val remove = TextView(this).apply {
                text = "remove"
                setTextColor(accent)
                textSize = 12f
                setPadding(dp(8), 0, 0, 0)
                setOnClickListener {
                    AccessControl.clearRule(this@MainActivity, label)
                    renderAccessCard()
                }
            }
            row.addView(name)
            row.addView(remove)
            b.accessRules.addView(row)
        }

        for ((label, expiry) in sessions) {
            val tv = TextView(this).apply {
                text = "$label  allowed until ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(expiry))}"
                setTextColor(dim)
                textSize = 11f
                setPadding(0, dp(2), 0, 0)
            }
            b.accessRules.addView(tv)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /* ---------------- drawer + links ---------------- */

    private fun bindDrawer() {
        // The drawer is opened by dragging from the left edge (no summon button).
        // The scrim / backdrop still taps to close.
        b.drawerScrim.setOnClickListener { toggleDrawer(false) }
        b.drawerPanel.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_MOVE -> {
                    // Dragging the panel leftwards closes the drawer.
                    if (event.rawX - dragStartX < -drawerCloseThresholdPx) {
                        toggleDrawer(false)
                    }
                    false
                }
                MotionEvent.ACTION_DOWN -> { dragStartX = event.rawX; false }
                else -> false
            }
            false
        }
        setupDrawerDrag()
        b.drawerGithub.setOnClickListener { toggleDrawer(false); openUrl("https://github.com/ImmortalBeggar") }
        b.drawerGmail.setOnClickListener { toggleDrawer(false); openUrl("https://mail.google.com") }
        b.drawerTelegram.setOnClickListener { toggleDrawer(false); openUrl("https://t.me/Fellow_cultivators_chat_group") }
        b.drawerDrive.setOnClickListener { toggleDrawer(false); openUrl("https://drive.google.com") }
        b.drawerTermux.setOnClickListener { toggleDrawer(false); openUrl("https://termux.com") }
        b.drawerXchat.setOnClickListener { toggleDrawer(false); openUrl("https://xchat.com") }
        // About card links: open in the browser; they are also text-selectable so they can be copied.
        b.aboutGithub.setOnClickListener { openUrl("https://github.com/ImmortalBeggar/ptilo") }
        b.aboutTelegram.setOnClickListener { openUrl("https://t.me/Fellow_cultivators_chat_group") }
        b.aboutDocs.setOnClickListener { openUrl("https://immortalbeggar.github.io/ptilo/") }

        renderProfile()
        b.btnProfileNext.setOnClickListener { cycleProfile() }
        renderDriveStatus()
        b.btnDriveLink.setOnClickListener { showDriveLinkDialog() }
        b.btnDriveUpload.setOnClickListener { uploadLogsToDrive() }
        renderCloudShell()
        b.btnCloudShell.setOnClickListener { showCloudShellDialog() }
        b.btnDriveUploadFile.setOnClickListener { pickUpload.launch(arrayOf("*/*")) }
        b.btnCloudShellRun.setOnClickListener { openCloudShellInTermux() }
        renderTheme()
        b.btnThemeNext.setOnClickListener { cycleTheme() }
        b.btnSciBrowser.setOnClickListener {
            toggleDrawer(false)
            startActivity(Intent(this, SciBrowserActivity::class.java))
        }
        b.btnAdvanced.setOnClickListener { showAdvancedDialog() }
        b.btnAccelerators.setOnClickListener {
            toggleDrawer(false)
            startActivity(Intent(this, AcceleratorsActivity::class.java))
        }
        b.btnAiAssistant.setOnClickListener {
            toggleDrawer(false)
            startActivity(Intent(this, AiAssistantActivity::class.java))
        }
        b.btnMeshLab.setOnClickListener {
            toggleDrawer(false)
            startActivity(Intent(this, MeshLabActivity::class.java))
        }
        b.btnMeshNetwork.setOnClickListener {
            toggleDrawer(false)
            startActivity(Intent(this, MeshNetworkActivity::class.java))
        }
        b.btnMia.setOnClickListener {
            toggleDrawer(false)
            startActivity(Intent(this, MiaActivity::class.java))
        }
        renderAccelStatus()
        renderMiaStatus()
        b.drawerVersion.text = "Ptilo v${BuildConfig.VERSION_NAME} • MIT • OHWL v2"
        b.subtitleVersion.text = "Ptilo v${BuildConfig.VERSION_NAME}  •  ${BuildConfig.VERSION_CODE}"
    }

    private fun renderAccelStatus() {
        b.drawerAccelStatus.text = runCatching { NpuPacks.statusLine(this) }
            .getOrDefault("GPU / NPU delegate packs")
    }

    private fun renderMiaStatus() {
        b.drawerMiaStatus.text = runCatching {
            val t = MiaSettings.getTier(this)
            "Mia • ${t.label} • TTS ${if (prefs.getBoolean("mia_speak", true)) "on" else "off"}"
        }.getOrDefault("local AI assistant • TTS")
    }

    private fun renderProfile() {
        val p = ViewProfile.get(this)
        b.drawerProfile.text = "profile: ${p.label}"
        // apply visibility
        b.tabCompute.visibility = if (ViewProfile.showCompute(p)) View.VISIBLE else View.GONE
        b.tabLab.visibility = if (ViewProfile.showLab(p)) View.VISIBLE else View.GONE
        b.tabLogs.visibility = if (ViewProfile.showLogs(p)) View.VISIBLE else View.GONE
    }

    private fun cycleProfile() {
        val all = ViewProfile.Profile.values()
        val cur = ViewProfile.get(this)
        val next = all[(all.indexOf(cur) + 1) % all.size]
        ViewProfile.set(this, next)
        renderProfile()
        toast("Profile: ${next.label}")
    }

    private fun renderDriveStatus() {
        b.drawerDriveStatus.text = if (CloudDrive.isLinked(this)) "linked (${CloudDrive.email(this) ?: "token set"})" else "not linked (paste a Drive OAuth token)"
    }

    private fun showDriveLinkDialog() {
        val scroll = ScrollView(this)
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        scroll.addView(wrap)

        fun full(v: View) {
            v.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val status = TextView(this).apply {
            text = if (CloudDrive.isLinked(this@MainActivity))
                "Linked${CloudDrive.email(this@MainActivity)?.let { " as $it" } ?: ""} • folder: ${CloudDrive.folder(this@MainActivity)}"
            else "Not linked yet"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
            textSize = 12f
        }
        full(status); wrap.addView(status)

        val help = TextView(this).apply {
            text = "Browser sign-in, no terminal needed:\n" +
                "1. Tap OPEN GOOGLE CLOUD CONSOLE.\n" +
                "2. APIs & Services → Credentials → Create credentials → OAuth client ID.\n" +
                "3. Choose Desktop app, create it, and copy the client ID.\n" +
                "4. Paste it below, then tap SIGN IN WITH BROWSER.\n\n" +
                "The browser returns here automatically. Uploads only touch files Ptilo creates (drive.file scope)."
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            textSize = 11f
            setPadding(0, dp(8), 0, dp(4))
        }
        full(help); wrap.addView(help)

        fun action(label: String, primary: Boolean, onClick: () -> Unit): Button =
            Button(this).apply {
                text = label
                isAllCaps = true
                textSize = 11f
                if (primary) setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                setOnClickListener { onClick() }
                full(this)
            }

        wrap.addView(action("OPEN GOOGLE CLOUD CONSOLE", false) {
            openUrl("https://console.cloud.google.com/apis/credentials")
        })

        val idEd = EditText(this).apply {
            hint = "Google OAuth Client ID (Desktop app)"
            setText(GoogleAuth.clientId(this@MainActivity))
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        full(idEd); wrap.addView(idEd)

        val folderEd = EditText(this).apply {
            hint = "Drive folder (default: Ptilo)"
            setText(CloudDrive.folder(this@MainActivity))
            setSingleLine(true)
        }
        full(folderEd); wrap.addView(folderEd)

        lateinit var signIn: Button
        signIn = action("SIGN IN WITH BROWSER", true) {
            val cid = idEd.text.toString().trim()
            if (!cid.contains(".apps.googleusercontent.com")) {
                toast("Paste the OAuth client ID that ends in .apps.googleusercontent.com")
                return@action
            }
            GoogleAuth.setClientId(this, cid)
            CloudDrive.setFolder(this, folderEd.text.toString())
            signIn.isEnabled = false
            signIn.text = "WAITING FOR BROWSER…"
            toast("Opening Google sign-in in the browser…")
            Thread {
                val r = GoogleAuth.signIn(this)
                runOnUiThread {
                    signIn.isEnabled = true
                    signIn.text = "SIGN IN WITH BROWSER"
                    renderDriveStatus()
                    status.text = if (r.ok)
                        "Linked${r.email?.let { " as $it" } ?: ""} • folder: ${CloudDrive.folder(this)}"
                    else "Not linked — ${r.error}"
                    toast(if (r.ok) "Drive linked${r.email?.let { ": $it" } ?: ""}" else "Sign-in failed: ${r.error}")
                }
            }.start()
        }
        wrap.addView(signIn)

        wrap.addView(action("PASTE A TOKEN INSTEAD", false) { showDriveTokenDialog() })
        wrap.addView(action("SIGN OUT / UNLINK", false) {
            CloudDrive.setToken(this, null, null)
            GoogleAuth.setClientId(this, "")
            idEd.setText("")
            renderDriveStatus()
            status.text = "Not linked yet"
            toast("Google Drive unlinked")
        })

        val note = TextView(this).apply {
            text = "Tip: after sign-in, use UPLOAD LAST LOGS or UPLOAD FILE OR SCRIPT. " +
                "Files land in the folder above (created on first upload)."
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            textSize = 10f
            setPadding(0, dp(8), 0, 0)
        }
        full(note); wrap.addView(note)

        AlertDialog.Builder(this)
            .setTitle("Google Drive sign-in wizard")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDriveTokenDialog() {
        val ed = EditText(this).apply {
            hint = "OAuth access token with drive.file scope"
            setText(CloudDrive.token(this@MainActivity) ?: "")
            setSingleLine(false)
            minLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Paste a Drive token")
            .setMessage("Use this only if you already have a token (OAuth Playground, gcloud, etc.). " +
                "The guided browser sign-in above is easier and refreshable by signing in again.")
            .setView(ed)
            .setPositiveButton("Save") { _, _ ->
                val t = ed.text.toString().trim()
                CloudDrive.setToken(this, t.ifEmpty { null }, null)
                renderDriveStatus()
                toast(if (t.isEmpty()) "Drive unlinked" else "Token saved")
            }
            .setNeutralButton("Unlink") { _, _ ->
                CloudDrive.setToken(this, null, null)
                renderDriveStatus()
                toast("Drive unlinked")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAdvancedDialog() {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun full(v: View) {
            v.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val intro = TextView(this).apply {
            text = "The same knobs the shell can reach, without typing commands. " +
                "Per-sensor sliders stay in MODULES; these apply to every enabled sensor."
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            textSize = 11f
        }
        full(intro); wrap.addView(intro)

        fun action(label: String, onClick: () -> Unit) {
            wrap.addView(Button(this).apply {
                text = label
                isAllCaps = true
                textSize = 11f
                setOnClickListener { onClick() }
                full(this)
            })
        }

        lateinit var dlg: AlertDialog
        action("SET ALL SENSOR RATES") { showAllSensorRatesDialog() }
        action("SET ALL SENSOR DELAYS") { showAllSensorDelaysDialog() }
        action("DIAGNOSTICS / CAPS") { showDiagnosticsDialog() }
        action("ACCELERATORS / NPU PACKS") {
            runCatching { dlg.dismiss() }
            toggleDrawer(false)
            startActivity(Intent(this, AcceleratorsActivity::class.java))
        }
        action("AI ASSISTANT / OPEN CODE") {
            runCatching { dlg.dismiss() }
            toggleDrawer(false)
            startActivity(Intent(this, AiAssistantActivity::class.java))
        }
        action("MESH LABS / DISTRIBUTED COMPUTE") {
            runCatching { dlg.dismiss() }
            toggleDrawer(false)
            startActivity(Intent(this, MeshLabActivity::class.java))
        }
        action("MESH NETWORK DASHBOARD") {
            runCatching { dlg.dismiss() }
            toggleDrawer(false)
            startActivity(Intent(this, MeshNetworkActivity::class.java))
        }
        action("MIA — INTELLIGENT ASSISTANT") {
            runCatching { dlg.dismiss() }
            toggleDrawer(false)
            startActivity(Intent(this, MiaActivity::class.java))
        }
        action("OPEN LOGS") {
            runCatching { dlg.dismiss() }
            toggleDrawer(false)
            selectTab(Tab.LOGS)
        }
        action("VIEW ACCESS RULES") {
            runCatching { dlg.dismiss() }
            toggleDrawer(false)
            selectTab(Tab.DEVICE)
        }

        val note = TextView(this).apply {
            text = "Caps come from each sensor's maxRateHz(); delay 0 means follow the rate. " +
                "These settings are not persisted across restarts unless you save a preset."
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_dim))
            textSize = 10f
            setPadding(0, dp(8), 0, 0)
        }
        full(note); wrap.addView(note)

        dlg = AlertDialog.Builder(this)
            .setTitle("Advanced lab controls")
            .setView(ScrollView(this).apply { addView(wrap) })
            .setNegativeButton("Close", null)
            .create()
        dlg.show()
    }

    private fun showAllSensorRatesDialog() {
        val ed = EditText(this).apply {
            hint = "Hz (0 = each sensor's max / default)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle("All sensor rates")
            .setMessage("Sets the stream rate for every enabled sensor. Use 0 to let each sensor run at max/default.")
            .setView(ed)
            .setPositiveButton("Apply") { _, _ ->
                val hz = ed.text.toString().toIntOrNull() ?: 0
                var n = 0
                for (m in ModuleRegistry.all()) {
                    if (m.category != "Sensor" || !m.isEnabled) continue
                    runCatching {
                        m.execute((if (hz <= 0) "rate max" else "rate $hz").toByteArray())
                        m.sampleRateHz = hz
                        n++
                    }
                }
                toast("Rate ${if (hz <= 0) "max" else "$hz Hz"} applied to $n sensors")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAllSensorDelaysDialog() {
        val ed = EditText(this).apply {
            hint = "ms (0 = follow rate, 20–1000)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle("All sensor delays")
            .setMessage("Explicit listener delay for each sensor. 0 follows the requested rate; " +
                "higher values cut wake-ups and power. This bypasses the advertised minDelay floor.")
            .setView(ed)
            .setPositiveButton("Apply") { _, _ ->
                val ms = (ed.text.toString().toIntOrNull() ?: 0).coerceIn(0, 1000)
                var n = 0
                for (m in ModuleRegistry.all()) {
                    if (m is com.openhwlab.modules.DynamicSensorModule && m.isEnabled) {
                        runCatching {
                            m.execute("delay $ms".toByteArray())
                            n++
                        }
                    }
                }
                toast("Delay $ms ms applied to $n sensors")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDiagnosticsDialog() {
        val tv = TextView(this).apply {
            text = "Collecting…"
            setTextIsSelectable(true)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("Diagnostics / caps")
            .setView(ScrollView(this).apply { addView(tv) })
            .setNegativeButton("Close", null)
            .show()
        Thread {
            val sb = StringBuilder()
            sb.append("Ptilo ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
            sb.append("ABI ${Build.SUPPORTED_ABIS.joinToString(",")}\n")
            sb.append("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
            sb.append("Device ${Build.MANUFACTURER} ${Build.MODEL}\n")
            sb.append("Modules ${ModuleRegistry.all().size}, enabled ${ModuleRegistry.enabledCount()}\n")
            sb.append("Transport loopback TCP 127.0.0.1:47820 · OHWL v2\n\n")
            for (id in listOf<Byte>(0x01, 0x02, 0x03, 0x0A, 0x11)) {
                val m = ModuleRegistry.get(id) ?: continue
                sb.append("[").append(m.displayName).append("]\n")
                val out = runCatching { m.execute("info".toByteArray()).toString(Charsets.UTF_8) }.getOrNull()
                sb.append(out ?: "unavailable").append("\n\n")
            }
            sb.append("[Accelerators / NPU packs]\n")
            sb.append(runCatching {
                NpuPacks.status(applicationContext).toString(2)
            }.getOrDefault("unavailable")).append("\n\n")
            sb.append("[Sensor caps]\n")
            for (m in ModuleRegistry.all().filter { it.category == "Sensor" }) {
                val delay = (m as? com.openhwlab.modules.DynamicSensorModule)?.listenerDelayUs?.let {
                    if (it > 0) "${it / 1000} ms" else "auto"
                } ?: "n/a"
                sb.append(m.displayName).append(" · max ").append(m.maxRateHz()).append(" Hz · delay ")
                    .append(delay).append("\n")
            }
            runOnUiThread { tv.text = sb.toString() }
        }.start()
    }

    private fun uploadLogsToDrive() {
        if (!CloudDrive.isLinked(this)) { toast("Link Google Drive first"); return }
        val outs = recentUploadFiles()
        val names = (listOf("Daemon logs (snapshot)") + outs.map { it.name }).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Upload to Google Drive")
            .setItems(names) { _, which ->
                val file = if (which == 0) {
                    val log = java.io.File(cacheDir, "ohl-log-upload.txt")
                    log.writeText(OhlLog.snapshot().joinToString("\n"))
                    log
                } else outs[which - 1]
                toast("Uploading ${file.name}...")
                Thread {
                    val mime = when {
                        file.name.endsWith(".json") -> "application/json"
                        file.name.endsWith(".csv") -> "text/csv"
                        file.name.endsWith(".txt") || file.name.endsWith(".log") -> "text/plain"
                        else -> "application/octet-stream"
                    }
                    val r = CloudDrive.upload(this, file, mime)
                    runOnUiThread { toast(if (r.ok) "Uploaded: ${r.name}" else "Upload failed: ${r.error}") }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun recentUploadFiles(): List<java.io.File> {
        val dir = getExternalFilesDir(null) ?: filesDir
        val all = dir.walkTopDown().maxDepth(3)
            .filter { it.isFile && (it.name.endsWith(".ptiloexp") || it.name.endsWith(".ohlexp") || it.name.endsWith(".csv") || it.name.endsWith(".json") || it.name.endsWith(".log") || it.name.endsWith(".wav") || it.name.endsWith(".jpg")) }
            .sortedByDescending { it.lastModified() }
            .take(12)
            .toList()
        return all
    }

    private fun renderCloudShell() {
        val c = CloudShell.get(this)
        b.drawerCloudShell.text = if (c.host.isBlank()) "not configured" else CloudShell.sshCommand(c)
    }

    private fun showCloudShellDialog() {
        val c = CloudShell.get(this)
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 20, 40, 0) }
        val host = EditText(this).apply { hint = "host (e.g. 1.2.3.4)"; setText(c.host) }
        val user = EditText(this).apply { hint = "user"; setText(c.user) }
        val port = EditText(this).apply { hint = "port"; setText(c.port.toString()) }
        val key = EditText(this).apply { hint = "key path (optional)"; setText(c.keyPath) }
        wrap.addView(host); wrap.addView(user); wrap.addView(port); wrap.addView(key)
        AlertDialog.Builder(this)
            .setTitle("Cloud shell (SSH)")
            .setMessage("Configure an SSH target. Run the command in Termux to stream/work on a VM/cloud.")
            .setView(wrap)
            .setPositiveButton("Save") { _, _ ->
                val cfg = CloudShell.Cfg(host.text.toString(), user.text.toString(), port.text.toString().toIntOrNull() ?: 22, key.text.toString())
                CloudShell.set(this, cfg)
                renderCloudShell()
                val cmd = CloudShell.sshCommand(cfg)
                if (cmd.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ssh", cmd))
                    toast("SSH command copied")
                } else toast("Cloud shell cleared")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun queryDisplayName(uri: android.net.Uri): String? {
        return runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            }
        }.getOrNull()
    }

    /**
     * Hand the configured ssh command to Termux. Works when Termux is installed and
     * "allow-external-apps" is enabled; otherwise the command is copied to the clipboard.
     */
    private fun openCloudShellInTermux() {
        val c = CloudShell.get(this)
        val cmd = CloudShell.sshCommand(c)
        if (cmd.isEmpty()) { toast("Configure SSH first"); return }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ssh", cmd))
        val i = Intent("com.termux.RUN_COMMAND").apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/ssh")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", CloudShell.sshArgs(c))
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
        }
        val ok = runCatching { startService(i) }.isSuccess
        toast(
            if (ok) "Opening in Termux…"
            else "SSH command copied. Install Termux and enable allow-external-apps, then paste it."
        )
    }

    private fun renderTheme() {
        b.drawerTheme.text = "theme: ${ThemeMode.get(this).label}"
    }

    private fun cycleTheme() {
        val next = ThemeMode.next(this)
        ThemeMode.set(this, next)
        ThemeMode.apply(next)
        toast("Theme: ${next.label}")
        recreate()
    }

    private fun toggleDrawer(open: Boolean) {
        val root = b.drawerRoot
        val panel = b.drawerPanel
        val scrim = b.drawerScrim
        if (open) {
            panel.animate().translationX(0f).setDuration(200).start()
            scrim.animate().alpha(0.5f).setDuration(200).start()
            root.visibility = View.VISIBLE
        } else {
            panel.animate().translationX(-panel.width.toFloat()).setDuration(200)
            scrim.animate().alpha(0f).setDuration(200)
            root.visibility = View.GONE
        }
    }

    /**
     * Open the drawer by dragging from the left edge of the screen (no summon button).
     * A short drag starting within the left edge threshold opens it; the panel can be
     * dragged left (handled in bindDrawer) or the scrim tapped to close it.
     */
    private fun setupDrawerDrag() {
        val thresholdDp = 24
        val density = resources.displayMetrics.density
        val thresholdPx = thresholdDp * density

        b.drawerDragEdge.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragStartX
                    if (dx > thresholdPx) {
                        toggleDrawer(true)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragStartX = 0f
                    true
                }
                else -> true
            }
        }
    }

    private fun openUrl(url: String) {
        ExternalLinks.open(this, url)
    }

    /* ---------------- presets ---------------- */

    private fun bindPresets() {
        renderPresets()
        b.btnSavePreset.setOnClickListener { showSavePresetDialog() }
    }

    private fun showSavePresetDialog() {
        val d = AlertDialog.Builder(this)
        d.setTitle("New preset name")
        d.setMessage("The current enabled modules and rates become the preset.")
        val ed = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            hint = "e.g. exp 32"
        }
        d.setView(ed)
        d.setPositiveButton("Save") { _, _ ->
            val name = ed.text.toString().trim()
            if (name.isEmpty()) return@setPositiveButton
            PresetStore.save(this, name, capturePreset())
            renderPresets()
            toast("Preset saved: $name")
        }
        d.setNegativeButton("Cancel", null)
        d.show()
    }

    private fun capturePreset(): Map<Byte, PresetStore.Entry> {
        val out = LinkedHashMap<Byte, PresetStore.Entry>()
        for (m in ModuleRegistry.all()) {
            var rate: Int? = null
            if (m is com.openhwlab.modules.DynamicSensorModule) rate = m.sampleRateHz
            out[m.id] = PresetStore.Entry(m.isEnabled, rate)
        }
        return out
    }

    private fun applyPreset(name: String) {
        val entries = PresetStore.load(this, name)
        for ((id, e) in entries) {
            val m = ModuleRegistry.get(id) ?: continue
            val rc = ModuleRegistry.setModuleState(m.id, e.enabled, exposeTermux = true)
            if (rc != 0) {
                toast("Preset $name: ${m.displayName} failed (code $rc)")
                continue
            }
            if (e.rateHz != null) {
                val cmd = if (e.rateHz == 0) "rate max" else "rate ${e.rateHz}"
                runCatching { m.execute(cmd.toByteArray()) }
            }
        }
        renderPresets()
    }

    private fun renderPresets() {
        val names = PresetStore.list(this)
        val last = PresetStore.last(this)
        b.presetStatus.text = if (names.isEmpty()) "no presets yet"
            else "${names.size} preset${if (names.size == 1) "" else "s"} • last: $last"
        b.presetList.removeAllViews()
        for (n in names) {
            val tv = TextView(this).apply {
                text = n
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                textSize = 12f
                setPadding(0, dp(4), 0, 0)
                setOnClickListener { applyPreset(n) }
            }
            b.presetList.addView(tv)
        }
    }

    /* ---------------- beta updates ---------------- */

    private var pendingUpdate: UpdateManager.Release? = null
    private var updateBusy = false

    /**
     * In-app update channel. Nothing is installed without the user tapping the button and
     * then confirming in Android's package installer.
     */
    private fun bindUpdateCard() {
        renderUpdateCard()
        b.btnChannelBeta.setOnClickListener { setUpdateChannel(UpdateManager.CHANNEL_BETA) }
        b.btnChannelStable.setOnClickListener { setUpdateChannel(UpdateManager.CHANNEL_STABLE) }
        b.btnUpdateCheck.setOnClickListener { checkForUpdates(manual = true) }
        b.btnUpdateInstall.setOnClickListener { downloadAndInstall() }

        if (UpdateManager.shouldAutoCheck(this)) {
            ui.postDelayed({ checkForUpdates(manual = false) }, 1500)
        }
    }

    private fun renderUpdateCard() {
        val ch = UpdateManager.channel(this)
        b.updateVersion.text = UpdateManager.installedVersionLine()
        b.btnChannelBeta.alpha = if (ch == UpdateManager.CHANNEL_BETA) 1f else 0.45f
        b.btnChannelStable.alpha = if (ch == UpdateManager.CHANNEL_STABLE) 1f else 0.45f
        if (!updateBusy && pendingUpdate == null) {
            b.updateStatus.text = "$ch channel • " +
                if (UpdateManager.lastCheck(this) == 0L) "not checked yet" else "checked"
        }
    }

    private fun setUpdateChannel(ch: String) {
        if (updateBusy) return
        UpdateManager.setChannel(this, ch)
        pendingUpdate = null
        b.btnUpdateInstall.visibility = View.GONE
        renderUpdateCard()
        toast("Update channel: $ch")
        checkForUpdates(manual = true)
    }

    private fun checkForUpdates(manual: Boolean) {
        if (updateBusy) return
        updateBusy = true
        val ch = UpdateManager.channel(this)
        b.updateStatus.text = "checking $ch releases…"
        Thread {
            val latest = runCatching { UpdateManager.latest(applicationContext, ch) }.getOrNull()
            val newer = latest?.takeIf { it.isNewerThanThisApp }
            runOnUiThread {
                updateBusy = false
                pendingUpdate = newer
                when {
                    newer == null && latest == null ->
                        b.updateStatus.text = "could not reach GitHub (offline?)"
                    newer == null -> {
                        val tag = latest?.tag ?: "?"
                        val suffix = if (latest?.prerelease == true) " (beta)" else ""
                        b.updateStatus.text = "up to date • newest is $tag$suffix"
                    }
                    else -> {
                        b.updateStatus.text = "available: ${newer.tag}" +
                            (if (newer.prerelease) " (beta)" else "") +
                            " • ${newer.assetName}"
                        b.btnUpdateInstall.visibility = View.VISIBLE
                        b.btnUpdateInstall.text = "DOWNLOAD & INSTALL ${newer.versionName}"
                    }
                }
                if (manual && newer == null && latest != null) toast("Already up to date")
            }
        }.start()
    }

    private fun downloadAndInstall() {
        val rel = pendingUpdate ?: return
        if (updateBusy) return
        updateBusy = true
        b.btnUpdateInstall.isEnabled = false
        b.updateStatus.text = "downloading ${rel.assetName}…"

        Thread {
            val existing = UpdateManager.installedOrDownloaded(applicationContext, rel)
            val apk = existing ?: UpdateManager.download(applicationContext, rel) { pct ->
                runOnUiThread {
                    b.updateStatus.text = if (pct < 0) "downloading ${rel.assetName}…"
                    else "downloading ${rel.assetName}… $pct%"
                }
            }
            runOnUiThread {
                updateBusy = false
                b.btnUpdateInstall.isEnabled = true
                if (apk == null) {
                    b.updateStatus.text = "download failed — try again"
                    toast("Download failed")
                    return@runOnUiThread
                }
                val digest = UpdateManager.sha256(apk)
                b.updateStatus.text = "downloaded ${apk.name} (${apk.length() / 1024} KB)\n" +
                    "sha256 ${digest.take(16)}…"
                if (!UpdateManager.canInstall(this)) {
                    toast("Allow \"install unknown apps\" for OHL, then tap again")
                    UpdateManager.openInstallPermission(this)
                    return@runOnUiThread
                }
                if (UpdateManager.install(this, apk)) {
                    b.updateStatus.text = "installer opened — confirm the update"
                    log("Update ${rel.tag} handed to the system installer")
                } else {
                    toast("Could not open the installer")
                }
            }
        }.start()
    }

    /** Wire the per-sensor rate slider, shown only for rate-adjustable modules. */
    private fun bindRateRow(row: View, m: com.openhwlab.core.HardwareModule) {
        val rateRow = row.findViewById<LinearLayout>(R.id.moduleRateRow)
        val slider = row.findViewById<SeekBar>(R.id.moduleRateSlider)
        val label = row.findViewById<TextView>(R.id.moduleRateLabel)
        val maxLabel = row.findViewById<TextView>(R.id.moduleRateMax)
        val adjustable = m.maxRateHz() > 0
        if (!adjustable) { rateRow.visibility = View.GONE; return }
        rateRow.visibility = View.VISIBLE
        val steps = RATE_STEPS
        slider.max = steps.size - 1
        val current = if (m.sampleRateHz <= 0) 0 else {
            var best = 0; var dist = Int.MAX_VALUE
            for (i in steps.indices) {
                val d = kotlin.math.abs(steps[i] - m.sampleRateHz)
                if (d < dist) { dist = d; best = i }
            }
            best
        }
        slider.progress = current
        maxLabel.text = "max ${m.maxRateHz()} Hz"
        label.text = rateLabel(steps[current])
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) label.text = rateLabel(steps[progress])
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val hz = steps[sb?.progress ?: 0]
                runCatching {
                    m.execute((if (hz <= 0) "rate max" else "rate $hz").toByteArray())
                    m.sampleRateHz = hz
                }
                label.text = rateLabel(steps[sb?.progress ?: 0])
            }
        })
    }

    /** Sensor modules get an extra "delay" control: explicit listener delay (ms). */
    private fun bindDelayRow(row: View, m: com.openhwlab.core.HardwareModule) {
        val delayRow = row.findViewById<LinearLayout>(R.id.moduleDelayRow)
        if (m !is com.openhwlab.modules.DynamicSensorModule) {
            delayRow.visibility = View.GONE
            return
        }
        delayRow.visibility = View.VISIBLE
        val slider = row.findViewById<SeekBar>(R.id.moduleDelaySlider)
        val label = row.findViewById<TextView>(R.id.moduleDelayLabel)
        val value = row.findViewById<TextView>(R.id.moduleDelayValue)
        val dm = m as com.openhwlab.modules.DynamicSensorModule
        val steps = intArrayOf(20, 50, 100, 200)
        slider.max = steps.size - 1
        val current: Int
        val currentMs = if (dm.listenerDelayUs > 0) dm.listenerDelayUs / 1000 else -1
        if (currentMs in steps) {
            current = steps.indexOf(currentMs)
            label.text = "delay: ${currentMs} ms"
            value.text = "${currentMs} ms"
        } else {
            current = 0
            label.text = "delay: auto (follows rate)"
            value.text = "auto"
        }
        slider.progress = current
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) value.text = "${steps[progress]} ms"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val ms = steps[sb?.progress ?: 0]
                runCatching {
                    dm.execute(("delay $ms").toByteArray())
                    dm.listenerDelayUs = ms * 1000
                }
                label.text = "delay: ${ms} ms"
                value.text = "${ms} ms"
            }
        })
    }

    private fun rateLabel(hz: Int): String = if (hz <= 0) "max (fastest)" else "$hz Hz"

    /** One-tap sensor presets: enable all, unlock max rate, or disable all. */
    private fun setAllSensors(enable: Boolean, maxRate: Boolean) {
        if (!OpenHwLabService.running && enable) OpenHwLabService.start(this)
        val sensors = ModuleRegistry.all().filter { it.category == "Sensor" }
        var on = 0
        var failed = 0
        for (m in sensors) {
            if (maxRate) {
                runCatching { m.execute("rate max".toByteArray()) }
                m.sampleRateHz = 0
            }
            val rc = ModuleRegistry.setModuleState(m.id, enable, exposeTermux = true)
            if (rc == 0) on++ else if (enable) failed++
        }
        buildModuleList()
        val what = if (maxRate) "max rate" else if (enable) "enabled" else "disabled"
        toast("$on sensors $what" + if (failed > 0) " • $failed skipped" else "")
    }

    private fun refreshModuleValues() {
        if (!built) return
        val c = b.modulesContainer
        for (i in 0 until c.childCount) {
            val row = c.getChildAt(i)
            val key = row.tag as? String ?: continue
            val m = ModuleRegistry.getByKey(key) ?: continue
            val sw = row.findViewById<SwitchCompat>(R.id.moduleSwitch)
            if (sw.isChecked != m.isEnabled) sw.isChecked = m.isEnabled
            val tv = row.findViewById<TextView>(R.id.moduleValues)
            tv.text = if (!m.isEnabled) {
                "-"
            } else {
                val v = runCatching { m.snapshot() }.getOrDefault(FloatArray(0))
                if (v.isEmpty()) "(no data)" else formatValues(v)
            }
        }
        b.moduleSummary.text = "${ModuleRegistry.all().size} modules • ${ModuleRegistry.enabledCount()} enabled • " +
            "panicked=${DontPanicController.isPanicked.get()}"
    }

    private fun renderLogs() {
        val lines = OhlLog.snapshot()
        b.logText.text = if (lines.isEmpty()) "—" else lines.reversed().joinToString("\n")
    }

    private fun refreshHeader() {
        val panicked = DontPanicController.isPanicked.get()
        val running = OpenHwLabService.running
        updateButtons(running, panicked)
        b.statusChip.text = when { panicked -> "PANICKED"; running -> "RUNNING"; else -> "STOPPED" }
        b.statusChip.setTextColor(ContextCompat.getColor(this, when {
            panicked -> R.color.danger; running -> R.color.ok; else -> R.color.text_dim
        }))
        b.socketStatus.text = "127.0.0.1:${TokenStore.DEFAULT_PORT} • peer: ${OpenHwLabService.lastClient} • " +
            "served=${OpenHwLabService.requestsServed.get()} • thermal=${ThermalStatusName.get(this)}"
        b.aboutVersion.text = "Open Hardware Lab v${BuildConfig.VERSION_NAME} • " +
            "${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"} • ${ModuleRegistry.all().size} modules"
        b.aboutProtocol.text = "OHWL v2 • 127.0.0.1:${TokenStore.DEFAULT_PORT} • token: Downloads/${TokenStore.FILE_NAME}"
        b.aboutLicense.text = "MIT License • © 2026 Gorky Abrol (ImmortalBeggar) and friends"
        b.aboutAuthor.text = "By Gorky Abrol (ImmortalBeggar) & friends • Telegram: t.me/Fellow_cultivators_chat_group"

        b.aboutTips.text = "TIPS: ask for snapshots anytime (ohl sensors) • per-sensor rate sliders set the true sample rate • " +
            "delay control sets an explicit listener delay in ms (auto follows the rate)"
        b.aboutAdvanced.text = "ADVANCED: ohl logs <n> • recent log lines • ohl scan • hardware inventory • " +
            "ohl info • daemon status JSON • ohl update check [beta] • newest release"
        renderTouch()
    }

    /** Touch card: live service/capture state, refreshed by the 1 Hz ticker. */
    private fun renderTouch() {
        if (!::b.isInitialized) return
        val enabled = runCatching { TouchBridge.accessibilityEnabled(this) }.getOrDefault(false)
        val connected = TouchBridge.connected()
        val left = TouchBridge.captureLeftMs()
        b.touchStatus.text = when {
            !enabled -> "service: off • tap below, then turn it on in Settings"
            !connected -> "service: enabled • waiting for the system to connect it"
            left > 0 -> "service: on • capturing touch • ${left / 1000}s left"
            else -> "service: on • buttons streaming • capture off"
        }
        b.btnTouchService.text = when {
            !enabled -> getString(R.string.touch_enable_service)
            !connected -> "Open accessibility settings"
            else -> "Accessibility service is on"
        }
        b.btnTouchCapture.isEnabled = connected && TouchBridge.motionSupported() && left == 0L
        b.btnTouchCapture.alpha = if (b.btnTouchCapture.isEnabled) 1f else 0.4f
        b.btnTouchStop.isEnabled = left > 0
        b.btnTouchStop.alpha = if (left > 0) 1f else 0.5f
    }

    /** One scrollable panel with the shell cheat-sheet and the project facts. */
    private fun showHelp() {
        val helpText = buildHelpText()
        val tv = TextView(this).apply {
            text = helpText
            textSize = 12f
            setTextIsSelectable(true)
            setLineSpacing(4f, 1f)
            setPadding(36, 24, 36, 12)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("Help & info")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ -> copy("Open Hardware Lab help", helpText) }
            .show()
    }

    private fun buildHelpText(): String {
        val abis = Build.SUPPORTED_ABIS.joinToString(", ")
        val tier = runCatching {
            val s = ElasticHardwareProbe.scan(applicationContext)
            "${s.optString("tier")} • ${s.optLong("totalRamMb")} MB"
        }.getOrDefault("unknown")
        return """
            OPEN HARDWARE LAB v${BuildConfig.VERSION_NAME}
            A local hardware lab for any Android phone. No root, no cloud, no accounts.

            CONNECT FROM ANY SHELL
              1. Copy ohl.py to the phone (Downloads or ~/ohl.py).
              2. Run: python3 ~/ohl.py up
              3. Then: ohl list | ohl snapshot 0x20 | ohl logs
            The token lives in Downloads/${TokenStore.FILE_NAME}; the socket listens only on
            127.0.0.1:${TokenStore.DEFAULT_PORT}. Nothing leaves the device.

            USEFUL COMMANDS
              ohl scan              device + sensor inventory
              ohl sensors           35+ sensors with ids and rates
              ohl list              every module, what is on
              ohl watch 0x20 50     live samples in the terminal
              ohl stream 0x20 100   raw frames for your own scripts
              ohl hardware          full capability report
              ohl experiment NAME 30 10      recorded bundle (CSV + manifest)
              ohl alarm 0x20 --axis 2 --above 20 --seconds 10
              ohl touch             buttons + digitizer status
              ohl touch on 30       sample tap positions for 30 s
              ohl stt listen 5000   one speech-to-text utterance
              ohl display           panel modes, HDR types, brightness
              ohl say "hello lab"   text to speech

            TOUCH & BUTTONS
              Hardware keys are observed through an accessibility service and never consumed,
              so volume and power keep working. Touch positions need the same service plus an
              opt-in capture window; while it runs Android does not deliver touches to apps,
              which is why it expires on its own.

            SCOPE AND SAFETY
              Every module is off until you enable it. DON'T PANIC stops everything instantly
              and blocks re-enabling until RESET. Camera, mic and location only use the normal
              Android permission model.

            MODULE ${ModuleRegistry.all().size} • PROTOCOL OHWL v2 • ABI $abis
            DEVICE $tier
            LICENSE MIT for software, CC BY-SA 4.0 for public datasets.
            CODE github.com/ImmortalBeggar/ptilo
            © 2026 Gorky Abrol (ImmortalBeggar) and friends
            Telegram t.me/Fellow_cultivators_chat_group
        """.trimIndent()
    }

    private fun showLicense() {
        val tv = TextView(this).apply {
            text = MIT_LICENSE
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(36, 24, 36, 12)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("MIT License")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    companion object {
        /** Discrete choices for the per-sensor rate slider. 0 = SENSOR_DELAY_FASTEST (max). */
        private val RATE_STEPS = intArrayOf(0, 5, 10, 20, 50, 100, 200, 500, 1000)

        private const val MIT_LICENSE = """MIT License

Copyright (c) 2026 Gorky Abrol (ImmortalBeggar) and friends

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
"""
    }

    /** Make state obvious without relying on the notification. */
    private fun updateButtons(running: Boolean, panicked: Boolean) {
        val accent = ContextCompat.getColor(this, R.color.accent)
        val ok = ContextCompat.getColor(this, R.color.ok)
        val dim = ContextCompat.getColor(this, R.color.bg_card_2)
        val dark = ContextCompat.getColor(this, R.color.bg)

        // START becomes a live "RUNNING" state and disables itself
        if (running && !panicked) {
            b.btnStart.text = "● SERVICE RUNNING"
            b.btnStart.backgroundTintList = android.content.res.ColorStateList.valueOf(ok)
            b.btnStart.setTextColor(dark)
            b.btnStart.isEnabled = false
        } else {
            b.btnStart.text = getString(R.string.start_service)
            b.btnStart.backgroundTintList = android.content.res.ColorStateList.valueOf(accent)
            b.btnStart.setTextColor(dark)
            b.btnStart.isEnabled = true
        }

        // STOP only meaningful while running
        b.btnStop.isEnabled = running
        b.btnStop.alpha = if (running) 1f else 0.4f

        // Panic button flips to an alarm state
        if (panicked) {
            b.btnPanic.text = "!! HALTED !!"
            b.btnResetPanic.alpha = 1f
        } else {
            b.btnPanic.text = getString(R.string.dont_panic)
            b.btnResetPanic.alpha = 0.5f
        }

        // Status chip pulses by color
        b.subtitleText.alpha = if (running) 1f else 0.45f
    }

    private fun formatValues(v: FloatArray): String {
        if (v.isEmpty()) return "-"
        val sb = StringBuilder()
        val n = minOf(v.size, 10)
        for (i in 0 until n) {
            if (i > 0) sb.append("  ")
            sb.append("%.3f".format(v[i]))
        }
        if (v.size > n) sb.append(" …+").append(v.size - n)
        return sb.toString()
    }

    private fun requestNeededPermissions() {
        val want = mutableListOf<String>()
        fun add(p: String) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) want.add(p)
        }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= 20) add(Manifest.permission.BODY_SENSORS)
        if (Build.VERSION.SDK_INT >= 29) add("android.permission.ACTIVITY_RECOGNITION")
        if (want.isNotEmpty()) ActivityCompat.requestPermissions(this, want.distinct().toTypedArray(), 100)
    }

    private fun copy(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("Copied")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun log(msg: String) { OhlLog.i("ui", msg) }
}
