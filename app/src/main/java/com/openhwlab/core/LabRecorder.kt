package com.openhwlab.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app experiment recorder used by the LAB tab.
 *
 * Runs on a worker thread, samples every enabled module with the non-blocking
 * [HardwareModule.snapshot], and writes a portable bundle into the daemon output dir:
 *
 *   lab-<stamp>/sensors.csv
 *   lab-<stamp>/hardware_manifest.json
 *   lab-<stamp>/daemon.log
 *   lab-<stamp>/CITATION.bib
 *   lab-<stamp>/README.md
 *
 * The bundle can be listed and pulled from Termux (`ohl.py outls`, `ohl.py pull`).
 */
object LabRecorder {
    private const val MAX_SECONDS = 600
    private const val MAX_HZ = 200
    private const val MAX_ROWS_TEXT = 100_000

    private val active = AtomicBoolean(false)

    @Volatile var running: Boolean = false
        private set
    @Volatile var rows: Long = 0
        private set
    @Volatile var status: String = "idle"
        private set
    @Volatile var lastDir: String? = null
        private set
    @Volatile private var stopRequested = false

    /** Returns null when started, or a short error string. */
    fun start(ctx: Context, seconds: Int, hz: Int): String? {
        if (!active.compareAndSet(false, true)) return "already recording"
        val secs = seconds.coerceIn(1, MAX_SECONDS)
        val rate = hz.coerceIn(1, MAX_HZ)
        val app = ctx.applicationContext
        running = true
        stopRequested = false
        rows = 0
        status = "starting…"

        Thread({
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dir = File(FileIo.outDir(app), "lab-$stamp").apply { mkdirs() }
            lastDir = dir.absolutePath
            try {
                writeManifest(app, dir, secs, rate)
                var n = 0L
                val csv = File(dir, "sensors.csv").bufferedWriter()
                csv.use { w ->
                    w.write("ts_ns,id,key,values\n")
                    val end = System.currentTimeMillis() + secs * 1000L
                    val interval = (1000L / rate).coerceAtLeast(1L)
                    while (!stopRequested && System.currentTimeMillis() < end) {
                        val ts = ModuleRegistry.monotonicNanos()
                        for (m in ModuleRegistry.all()) {
                            if (!m.isEnabled) continue
                            val vals = runCatching { m.snapshot() }.getOrDefault(FloatArray(0))
                            if (vals.isEmpty()) continue
                            val sb = StringBuilder(96)
                            sb.append(ts).append(',').append(m.id.toInt() and 0xFF).append(',')
                                .append(m.key).append(',')
                            for (i in vals.indices) {
                                if (i > 0) sb.append(';')
                                sb.append(String.format(Locale.US, "%.6f", vals[i]))
                            }
                            sb.append('\n')
                            w.write(sb.toString())
                            n++
                            if (n >= MAX_ROWS_TEXT) break
                        }
                        rows = n
                        status = "recording • $n rows"
                        Thread.sleep(interval)
                    }
                }
                writeLog(dir)
                writeCitation(dir, secs, rate, n)
                writeReadme(dir, stamp, secs, rate, n)
                status = "${if (stopRequested) "stopped" else "done"} • $n rows • ${dir.name}"
                OhlLog.i("lab", "experiment $status")
            } catch (t: Throwable) {
                status = "failed: ${t.message}"
                OhlLog.i("lab", "experiment failed: ${t.message}")
            } finally {
                running = false
                active.set(false)
            }
        }, "ohl-lab-recorder").apply { isDaemon = true }.start()
        return null
    }

    fun stop() {
        if (!running) return
        stopRequested = true
        status = "stopping…"
    }

    private fun writeManifest(ctx: Context, dir: File, secs: Int, hz: Int) {
        val modules = JSONArray()
        for (m in ModuleRegistry.all()) {
            modules.put(JSONObject()
                .put("id", m.id.toInt() and 0xFF)
                .put("key", m.key)
                .put("name", m.displayName)
                .put("category", m.category)
                .put("enabled", m.isEnabled))
        }
        val o = JSONObject()
            .put("generatedAt", System.currentTimeMillis())
            .put("software", JSONObject()
                .put("name", "Open Hardware Lab")
                .put("version", com.openhwlab.BuildConfig.VERSION_NAME)
                .put("protocol", Protocol.VERSION.toInt())
                .put("license", "MIT"))
            .put("device", ElasticHardwareProbe.scan(ctx))
            .put("requestedSeconds", secs)
            .put("requestedHz", hz)
            .put("enabledCount", ModuleRegistry.enabledCount())
            .put("modules", modules)
        File(dir, "hardware_manifest.json").writeText(o.toString(2))
    }

    private fun writeLog(dir: File) {
        runCatching { File(dir, "daemon.log").writeText(OhlLog.snapshot().joinToString("\n")) }
    }

    private fun writeCitation(dir: File, secs: Int, hz: Int, rows: Long) {
        val text = buildString {
            append("@misc{ohwlab,\n")
            append("  title        = {Open Hardware Lab experiment bundle},\n")
            append("  author       = {Gorky Abrol (ImmortalBeggar) and friends},\n")
            append("  year         = {").append(SimpleDateFormat("yyyy", Locale.US).format(Date()))
                .append("},\n")
            append("  note         = {").append(secs).append(" s at ").append(hz)
                .append(" Hz, ").append(rows)
                .append(" rows; OHWL v2 protocol},\n")
            append("  howpublished = {MIT-licensed software; datasets CC BY-SA 4.0}\n")
            append("}\n")
        }
        runCatching { File(dir, "CITATION.bib").writeText(text) }
    }

    private fun writeReadme(dir: File, stamp: String, secs: Int, hz: Int, rows: Long) {
        val text = """
            # OHWLab experiment $stamp

            Generated by the in-app LAB recorder.

            - duration: $secs s at $hz Hz
            - rows: $rows
            - modules: ${ModuleRegistry.all().size} total, ${ModuleRegistry.enabledCount()} enabled

            Files:
            - `sensors.csv` — `ts_ns,id,key,values`
            - `hardware_manifest.json` — device, modules, version
            - `daemon.log` — recent daemon lines
            - `CITATION.bib` — citation stub

            Software: MIT. Datasets: CC BY-SA 4.0.
        """.trimIndent()
        runCatching { File(dir, "README.md").writeText(text) }
    }
}
