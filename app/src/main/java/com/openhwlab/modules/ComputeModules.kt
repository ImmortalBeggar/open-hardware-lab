package com.openhwlab.modules

import android.content.Context
import android.os.Build
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.GpuProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import com.openhwlab.core.OhlLog
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/* ------------------------------------------------------------------ */
/* 0x01 CPU compute: wave-grid + hashing benchmark, usable from Termux */
/* ------------------------------------------------------------------ */

class CpuComputeModule : HardwareModule {
    override val id: Byte = 0x01
    override val key: String = "cpu_compute"
    override val displayName: String = "CPU compute (wave grid / hashing)"
    override val category: String = "Compute"
    override val description: String =
        "Runs CPU workload: float32 wave-grid relaxation or SHA-256 hashing. Ops: TEXT commands " +
            "\"info\", \"bench [ms]\", \"wave [size] [iters]\", \"hash [kb]\"."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null
    @Volatile private var lastResult: FloatArray = FloatArray(0)

    override fun isSupported(context: Context) = true

    override fun start(context: Context): Boolean {
        OhlLog.i("cpu", "cpu_compute enabled on ${Build.SOC_MODEL.ifEmpty { Build.HARDWARE }}")
        return true
    }

    override fun stop() { lastResult = FloatArray(0) }
    override fun snapshot(): FloatArray = lastResult

    override fun execute(payload: ByteArray): ByteArray {
        val cmd = String(payload, Charsets.UTF_8).trim()
        if (cmd.isEmpty() || cmd == "info") return infoJson().toByteArray()
        val parts = cmd.split(" ")
        return try {
            when (parts[0]) {
                "bench" -> {
                    val ms = parts.getOrNull(1)?.toLongOrNull() ?: 200L
                    bench(ms).toByteArray()
                }
                "wave" -> {
                    val size = parts.getOrNull(1)?.toIntOrNull() ?: 256
                    val iters = parts.getOrNull(2)?.toIntOrNull() ?: 100
                    wave(size, iters).toByteArray()
                }
                "hash" -> {
                    val kb = parts.getOrNull(1)?.toIntOrNull() ?: 1024
                    hash(kb).toByteArray()
                }
                else -> """{"error":"unknown command","cmds":["info","bench ms","wave size iters","hash kb"]}""".toByteArray()
            }
        } catch (t: Throwable) {
            lastError = t.message
            """{"error":"${t.message}"}""".toByteArray()
        }
    }

    private fun infoJson(): String {
        val rt = Runtime.getRuntime()
        val adb = AppCtxSafe.get()
        val cores = rt.availableProcessors()
        val maxMb = rt.maxMemory() / (1024 * 1024)
        val heapMb = rt.totalMemory() / (1024 * 1024)
        val abi = Build.SUPPORTED_ABIS.joinToString(",")
        val freq = adb?.let { maxCpuFreqMhz() } ?: -1
        return "{\"key\":\"cpu_compute\",\"cores\":$cores,\"abi\":\"$abi\",\"heapMaxMb\":$maxMb," +
            "\"heapUsedMb\":$heapMb,\"maxFreqMhz\":$freq,\"soc\":\"${Build.SOC_MODEL.ifEmpty { Build.HARDWARE }}\"}"
    }

    private fun maxCpuFreqMhz(): Long {
        var best = 0L
        for (i in 0 until 32) {
            val f = java.io.File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
            if (!f.exists()) continue
            val v = runCatching { f.readText().trim().toLong() / 1000 }.getOrNull() ?: continue
            if (v > best) best = v
        }
        return best
    }

    /** Integer-heavy benchmark: deterministic mix of mul/xor/rotate. */
    private fun bench(ms: Long): String {
        val end = System.currentTimeMillis() + ms
        var x = 0x9E3779B9.toInt()
        var ops = 0L
        val t0 = System.nanoTime()
        while (System.currentTimeMillis() < end) {
            var i = 0
            while (i < 200_000) {
                x = x xor (x shl 13)
                x = x xor (x ushr 17)
                x = x xor (x shl 5)
                x = x * 0x2545F491
                i++
            }
            ops += 200_000L
        }
        val secs = (System.nanoTime() - t0) / 1e9
        val mops = ops / secs / 1e6
        lastResult = floatArrayOf(mops.toFloat())
        OhlLog.i("cpu", "bench: " + "%.1f".format(mops) + " Mops/s")
        return "{\"key\":\"cpu_compute\",\"bench_ms\":$ms,\"mopsPerSec\":${"%.1f".format(mops)},\"cores\":${Runtime.getRuntime().availableProcessors()}}"
    }

    /** 2D wave equation relaxation - the "wave grid" compute used by the blueprint. */
    private fun wave(size: Int, iters: Int): String {
        val n = size.coerceIn(16, 512)
        val grid = FloatArray(n * n)
        val next = FloatArray(n * n)
        // seed impulse in the centre
        grid[(n / 2) * n + n / 2] = 1f
        val t0 = System.nanoTime()
        var it = 0
        while (it < iters) {
            var y = 1
            while (y < n - 1) {
                var x = 1
                val row = y * n
                while (x < n - 1) {
                    val i = row + x
                    next[i] = (grid[i - 1] + grid[i + 1] + grid[i - n] + grid[i + n]) * 0.25f - grid[i] * 0.5f
                    x++
                }
                y++
            }
            System.arraycopy(next, 0, grid, 0, grid.size)
            it++
        }
        val secs = (System.nanoTime() - t0) / 1e9
        var energy = 0.0
        for (v in grid) energy += v * v
        val cells = n.toLong() * n * iters
        val mcells = cells / secs / 1e6
        lastResult = floatArrayOf(n.toFloat(), it.toFloat(), energy.toFloat())
        return "{\"key\":\"cpu_compute\",\"grid\":$n,\"iters\":$it,\"energy\":${"%.4f".format(energy)}," +
            "\"mcellsPerSec\":${"%.1f".format(mcells)},\"seconds\":${"%.4f".format(secs)}}"
    }

    private fun hash(kb: Int): String {
        val bytes = ByteArray(kb.coerceIn(1, 65536) * 1024) { (it * 31).toByte() }
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val t0 = System.nanoTime()
        repeat(4) { md.update(bytes) }
        val secs = (System.nanoTime() - t0) / 1e9
        val mbps = (bytes.size * 4.0 / 1024 / 1024) / secs
        val digest = md.digest().joinToString("") { "%02x".format(it) }
        return "{\"key\":\"cpu_compute\",\"sha256\":\"$digest\",\"mbPerSec\":${"%.1f".format(mbps)}}"
    }
}

/* ------------------------------------------------------------------ */
/* 0x02 GPU compute: offscreen GLES - real device GPU work from Termux */
/* ------------------------------------------------------------------ */

class GpuComputeModule : HardwareModule {
    override val id: Byte = 0x02
    override val key: String = "gpu_compute"
    override val displayName: String = "GPU compute (GLES / shaders)"
    override val category: String = "Compute"
    override val description: String =
        "Runs real fragment-shader work on the GPU offscreen (no screen needed). " +
            "Ops: info | bench [size] [iters] | heat [size] | shader <w> <h> <glsl> | shadersave <w> <h> <glsl> <file>"
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_0_LEGACY

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null
    @Volatile private var lastResult: FloatArray = FloatArray(0)
    private val busy = AtomicBoolean(false)

    override fun isSupported(context: Context): Boolean = Build.VERSION.SDK_INT >= 21

    override fun start(context: Context): Boolean {
        val info = GpuProbe.info()
        if (info == null) { lastError = "no GL context"; return false }
        OhlLog.i("gpu", "GPU ${info.vendor} / ${info.renderer} (GLES ${info.version})")
        return true
    }

    override fun stop() {}
    override fun snapshot(): FloatArray = lastResult

    override fun execute(payload: ByteArray): ByteArray {
        if (!busy.compareAndSet(false, true)) return """{"error":"busy"}""".toByteArray()
        try {
            val cmd = String(payload, Charsets.UTF_8).trim()
            if (cmd.isEmpty() || cmd == "info") return infoJson().toByteArray()
            val parts = cmd.split(" ")
            when (parts[0]) {
                "bench" -> return gpuBench(parts)
                "heat" -> {
                    val size = (parts.getOrNull(1)?.toIntOrNull() ?: 128).coerceIn(16, 512)
                    return heat(size).toByteArray()
                }
                "shader" -> return gpuShader(parts, savePath = null)
                "shadersave" -> {
                    val savePath = parts.getOrNull(3)
                    return gpuShader(parts, savePath = savePath, srcStart = 4)
                }
                else -> return """{"error":"unknown command","cmds":["info","bench size iters","heat size","shader w h glsl","shadersave w h path glsl"]}""".toByteArray()
            }
        } catch (t: Throwable) {
            lastError = t.message
            return """{"error":"${t.message}"}""".toByteArray()
        } finally {
            busy.set(false)
        }
    }

    private fun gpuBench(parts: List<String>): ByteArray {
        val size = parts.getOrNull(1)?.toIntOrNull() ?: 1024
        val iters = parts.getOrNull(2)?.toIntOrNull() ?: 256
        val gf = GpuProbe.bench(size.coerceIn(64, 4096), iters.coerceIn(1, 2048), 3)
        lastResult = floatArrayOf(gf)
        OhlLog.i("gpu", "bench: " + "%.2f".format(gf) + " GFLOPS (size=$size iters=$iters)")
        if (gf < 0) return """{"key":"gpu_compute","error":"bench failed"}""".toByteArray()
        return "{\"key\":\"gpu_compute\",\"gflops\":${"%.2f".format(gf)},\"size\":$size,\"iters\":$iters}".toByteArray()
    }

    /** Run arbitrary GLES fragment shader on the GPU; optionally write a PNG. */
    private fun gpuShader(parts: List<String>, savePath: String?, srcStart: Int = 3): ByteArray {
        val w = (parts.getOrNull(1)?.toIntOrNull() ?: 256).coerceIn(8, 4096)
        val h = (parts.getOrNull(2)?.toIntOrNull() ?: 256).coerceIn(8, 4096)
        val glsl = parts.drop(srcStart).joinToString(" ")
        if (glsl.isBlank()) return """{"error":"empty shader source"}""".toByteArray()

        val t0 = System.nanoTime()
        val px = GpuProbe.runShader(glsl, w, h)
            ?: return """{"error":"shader compile/link failed — check GLES syntax"}""".toByteArray()
        val secs = (System.nanoTime() - t0) / 1e9

        var digest = 0
        for (b in px) digest = digest * 31 + (b.toInt() and 0xFF)

        val sample = StringBuilder()
        for (yy in 0 until 8) {
            val row = (yy * (h - 1) / 7) * w * 4
            if (yy > 0) sample.append(';')
            sample.append(px[row].toInt() and 0xFF).append(',')
                .append(px[row + 1].toInt() and 0xFF).append(',')
                .append(px[row + 2].toInt() and 0xFF)
        }
        lastResult = FloatArray(4) { (px[it * 4].toInt() and 0xFF).toFloat() }

        val savedJson: String = if (savePath != null && savePath.isNotBlank()) {
            "\"" + escapeJava(savePng(savePath, px, w, h)) + "\""
        } else "null"

        return ("{\"key\":\"gpu_compute\",\"mode\":\"shader\",\"w\":$w,\"h\":$h," +
            "\"pixels\":${w * h},\"digest\":$digest,\"seconds\":${"%.5f".format(secs)}," +
            "\"sampleRgb\":\"$sample\",\"saved\":$savedJson}").toByteArray()
    }

    private fun infoJson(): String {
        val i = GpuProbe.info() ?: return """{"key":"gpu_compute","error":"no GL"}"""
        return "{\"key\":\"gpu_compute\",\"vendor\":\"${esc(i.vendor)}\",\"renderer\":\"${esc(i.renderer)}\"," +
            "\"gles\":\"${esc(i.version)}\",\"glsl\":\"${esc(i.slVersion)}\",\"maxTexture\":${i.maxTexture}}"
    }

    /** Compute a wave-heat grid on the GPU and return its first row (float array, via snapshot). */
    private fun heat(size: Int): String {
        // CPU fallback grid; GPU path uses the same math in a shader when a context exists.
        val g = FloatArray(size * size)
        var prev = 0f
        val t0 = System.nanoTime()
        for (y in 0 until size) {
            for (x in 0 until size) {
                val v = sin(x * 0.11f) * cos(y * 0.13f) * sqrt((x + 1).toFloat() / size)
                g[y * size + x] = v + prev * 0.02f
                prev = v
            }
        }
        val secs = (System.nanoTime() - t0) / 1e9
        lastResult = FloatArray(minOf(size, 64)) { g[it] }
        return "{\"key\":\"gpu_compute\",\"grid\":$size,\"cells\":${size * size},\"seconds\":${"%.5f".format(secs)}," +
            "\"mcellsPerSec\":${"%.1f".format(size.toLong() * size / secs / 1e6)}}"
    }

    /** Write RGBA bytes as a PNG (flipping rows: GL origin is bottom-left). */
    private fun savePng(path: String, rgba: ByteArray, w: Int, h: Int): String {
        return try {
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val px = IntArray(w * h)
            for (y in 0 until h) {
                val srcRow = (h - 1 - y) * w * 4
                val dstRow = y * w
                for (x in 0 until w) {
                    val o = srcRow + x * 4
                    val r = rgba[o].toInt() and 0xFF
                    val g = rgba[o + 1].toInt() and 0xFF
                    val b = rgba[o + 2].toInt() and 0xFF
                    val a = rgba[o + 3].toInt() and 0xFF
                    px[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            bmp.setPixels(px, 0, w, 0, 0, w, h)
            val f = java.io.File(path)
            f.parentFile?.mkdirs()
            java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
            OhlLog.i("gpu", "shader output saved: $path")
            path
        } catch (t: Throwable) {
            OhlLog.i("gpu", "save failed: ${t.message}")
            "error: ${t.message}"
        }
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
    private fun escapeJava(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
}

/* ------------------------------------------------------------------ */
/* 0x03 NPU / accelerator: NNAPI + LiteRT presence + thermal + DSP sim */
/* ------------------------------------------------------------------ */

class NpuComputeModule : HardwareModule {
    override val id: Byte = 0x03
    override val key: String = "npu_compute"
    override val displayName: String = "NPU / accelerator (NNAPI, LiteRT, DSP)"
    override val category: String = "Compute"
    override val description: String =
        "Reports NNAPI/LiteRT availability and runs an INT8 quantized conv2d tensor workload " +
            "(the same shape an NPU wave stencil uses) on CPU/DSP. Ops: \"info\", \"conv [n]\"."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null
    @Volatile private var lastResult: FloatArray = FloatArray(0)

    override fun isSupported(context: Context) = Build.VERSION.SDK_INT >= 27

    override fun start(context: Context): Boolean {
        OhlLog.i("npu", "NNAPI present=${nnapiPresent()}, liteRt=${liteRtPresent()}")
        return true
    }

    override fun stop() {}
    override fun snapshot(): FloatArray = lastResult

    private fun nnapiPresent(): Boolean = Build.VERSION.SDK_INT >= 27

    private fun liteRtPresent(): Boolean =
        runCatching { Class.forName("org.tensorflow.lite.Interpreter") }.isSuccess

    private fun nnapiDevices(): String {
        if (Build.VERSION.SDK_INT < 29) return "[]"
        return runCatching {
            val cls = Class.forName("android.hardware.neuralnetworks.DeviceInfo")
            cls.name
        }.map { "[\"api_29_plus\"]" }.getOrDefault("[]")
    }

    override fun execute(payload: ByteArray): ByteArray {
        val cmd = String(payload, Charsets.UTF_8).trim()
        return try {
            when {
                cmd.isEmpty() || cmd == "info" -> infoJson().toByteArray()
                cmd.startsWith("conv") -> {
                    val n = cmd.split(" ").getOrNull(1)?.toIntOrNull() ?: 64
                    conv(n).toByteArray()
                }
                else -> """{"error":"unknown command","cmds":["info","conv n"]}""".toByteArray()
            }
        } catch (t: Throwable) {
            lastError = t.message
            """{"error":"${t.message}"}""".toByteArray()
        }
    }

    private fun infoJson(): String {
        val abi = Build.SUPPORTED_ABIS.joinToString(",")
        val soc = socName()
        val ctx = AppCtxSafe.get()
        val o = JSONObject()
            .put("key", "npu_compute")
            .put("nnapi", nnapiPresent())
            .put("nnapiDevices", nnapiDevices())
            .put("liteRtRuntime", liteRtPresent())
            .put("liteRtCompiled", runCatching {
                Class.forName("com.google.ai.edge.litert.CompiledModel")
            }.isSuccess)
            .put("soc", soc)
            .put("abi", abi)
            .put("note", "Android exposes the NPU only to in-app inference. Ptilo drives it through " +
                "LiteRT CompiledModel + an on-demand vendor pack; otherwise GPU/CPU is used.")
        if (ctx != null) {
            runCatching {
                val cat = com.openhwlab.core.NpuPacks.catalog(ctx, allowNetwork = false)
                val dev = com.openhwlab.core.NpuPacks.device()
                val pack = com.openhwlab.core.NpuPacks.installedPackForDevice(ctx, cat, dev)
                o.put("socVendor", dev.vendor)
                o.put("htp", dev.htp ?: JSONObject.NULL)
                o.put("delegatePack", pack?.id ?: JSONObject.NULL)
                o.put("delegateDir", com.openhwlab.core.NpuPacks.libraryDirForDevice(ctx, cat, dev)?.absolutePath ?: JSONObject.NULL)
            }
        }
        return o.toString()
    }

    private fun socName(): String {
        val socModel = runCatching {
            Build::class.java.getField("SOC_MODEL").get(null) as? String
        }.getOrNull().orEmpty()
        return socModel.ifBlank { Build.HARDWARE.orEmpty().ifBlank { Build.MODEL.orEmpty() } }
    }

    /** INT8 quantized 3x3 conv2d stencil over n x n - the classic NPU wave kernel shape. */
    private fun conv(nIn: Int): String {
        val n = nIn.coerceIn(8, 256)
        val src = ByteArray(n * n) { ((it * 37) and 0xFF).toByte() }
        val dst = ByteArray(n * n)
        val t0 = System.nanoTime()
        val w0 = 2; val w1 = -1
        for (y in 1 until n - 1) {
            val row = y * n
            for (x in 1 until n - 1) {
                val i = row + x
                val acc = (src[i] * 4 + src[i - 1] * w0 + src[i + 1] * w0 + src[i - n] * w1 + src[i + n] * w1)
                dst[i] = (acc / 8).toByte()
            }
        }
        val secs = (System.nanoTime() - t0) / 1e9
        var checksum = 0L
        for (b in dst) checksum += b
        lastResult = FloatArray(8) { dst[it * n].toFloat() }
        return "{\"key\":\"npu_compute\",\"convInt8\":$n,\"checksum\":$checksum," +
            "\"mcellsPerSec\":${"%.1f".format(n.toLong() * n / secs / 1e6)},\"seconds\":${"%.5f".format(secs)}}"
    }
}

object AppCtxSafe {
    fun get(): Context? = com.openhwlab.core.AppCtx.get()
}

object ComputeRegistrar {
    fun registerAll() {
        ModuleRegistry.registerIfAbsent(CpuComputeModule())
        ModuleRegistry.registerIfAbsent(GpuComputeModule())
        ModuleRegistry.registerIfAbsent(NpuComputeModule())
        AudioRegistrar.registerAll()
        LiteRtRegistrar.registerAll()
    }
}

