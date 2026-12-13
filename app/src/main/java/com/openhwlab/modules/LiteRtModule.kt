package com.openhwlab.modules

import android.content.Context
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import com.openhwlab.core.NpuPacks
import com.openhwlab.core.OhlLog
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 0x11 LiteRT / NPU inference - real neural inference accelerated by NNAPI or the GPU delegate.
 *
 * Android only lets an app drive NNAPI/GPU delegate for models it loads itself, so this module
 * loads .tflite files from disk and runs them. Any Termux script can drop a model into the
 * models directory and invoke it - no app rebuild needed.
 *
 * Ops (text):
 *   info                        - runtime + delegate availability, model list
 *   list                        - available .tflite files
 *   run <model> [in1,in2,..]    - run inference; float inputs comma separated (default zeros)
 *   bench <model> [n]           - n timed runs, returns mean/p50 latency
 *   benchall                    - benchmark every model in the directory
 *   threads <n>                 - set interpreter thread count
 *   delegate <auto|cpu|nnapi|gpu|npu>
 *   packs                       - installed vendor delegate packs + detected SoC
 *   probe                       - strict NPU probe with the bundled add.tflite
 *   genwave [size] [iters]      - generate a wave-conv model, then you can run it
 */
class LiteRtModule : HardwareModule {
    override val id: Byte = 0x11
    override val key: String = "litert_infer"
    override val displayName: String = "LiteRT / NPU inference"
    override val category: String = "Compute"
    override val description: String =
        "Runs .tflite models with NNAPI or GPU delegate. Drop models into the app's models/ dir " +
            "and run them from any shell: exec 0x11 \"run mymodel.tflite 1,2,3\"."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_0_LEGACY

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    @Volatile private var lastResult: FloatArray = FloatArray(0)
    private val busy = AtomicBoolean(false)
    private val runtime by lazy { LiteRtBridge() }
    @Volatile private var delegate: String = "auto"
    @Volatile private var threads: Int = 4

    override fun isSupported(context: Context): Boolean = runtime.available()

    override fun start(context: Context): Boolean {
        if (!runtime.available()) {
            lastError = "LiteRT runtime not bundled in this build"
            return false
        }
        val dir = modelsDir(context)
        dir.mkdirs()
        // Also publish the directory to shared storage so models can be dropped from any shell.
        runCatching {
            val pub = java.io.File(android.os.Environment.getExternalStorageDirectory(), "Download/OpenHwLab-models")
            pub.mkdirs()
            // Seed with the bundled demo model so `bench add.tflite` works out of the box.
            val seed = java.io.File(dir, "add.tflite")
            if (!seed.exists()) {
                runCatching {
                    context.assets.open("add.tflite").use { input ->
                        seed.outputStream().use { input.copyTo(it) }
                    }
                }
            }
            java.io.File(dir, "README.txt").writeText(
                "Drop .tflite models here, or into " + pub.absolutePath + "\n" +
                "Then from Termux:  python3 ~/ohl.py exec 0x11 \"list\"\n"
            )
        }
        OhlLog.i("litert", "ready; models dir = ${dir.absolutePath}")
        return true
    }

    override fun stop() { lastResult = FloatArray(0) }

    override fun snapshot(): FloatArray = lastResult

    /** Where Termux can drop .tflite files. */
    fun modelsDir(context: Context): File =
        File(context.getExternalFilesDir(null), "OpenHwLab/models")

    override fun execute(payload: ByteArray): ByteArray {
        if (!busy.compareAndSet(false, true)) return """{"error":"busy"}""".toByteArray()
        try {
            val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
            if (!runtime.available()) return """{"error":"LiteRT not available in this build"}""".toByteArray()
            val cmd = String(payload, Charsets.UTF_8).trim()
            val parts = cmd.split(Regex("\\s+"))
            when {
                cmd.isEmpty() || parts[0] == "info" -> return infoJson(ctx).toByteArray()
                parts[0] == "list" -> return listJson(ctx).toByteArray()
                parts[0] == "threads" -> {
                    threads = (parts.getOrNull(1)?.toIntOrNull() ?: 4).coerceIn(1, 16)
                    return """{"key":"litert_infer","threads":$threads}""".toByteArray()
                }
                parts[0] == "delegate" -> {
                    delegate = parts.getOrNull(1) ?: "auto"
                    return """{"key":"litert_infer","delegate":"$delegate"}""".toByteArray()
                }
                parts[0] == "run" -> return run(ctx, parts)
                parts[0] == "bench" -> return bench(ctx, parts)
                parts[0] == "benchall" -> return benchAll(ctx)
                parts[0] == "packs" -> return NpuPacks.status(ctx).toString().toByteArray()
                parts[0] == "probe" -> return probe(ctx, parts)
                else -> return """{"error":"unknown command","cmds":["info","list","run model [in1,in2]","bench model [n]","benchall","threads n","delegate auto|cpu|nnapi|gpu|npu","packs","probe [model]"]}""".toByteArray()
            }
        } catch (t: Throwable) {
            lastError = t.message
            OhlLog.i("litert", "error: ${t.message}")
            return """{"error":"${t.message}"}""".toByteArray()
        } finally {
            busy.set(false)
        }
    }

    private fun infoJson(ctx: Context): String {
        val o = JSONObject()
        o.put("key", "litert_infer")
        o.put("available", runtime.available())
        o.put("compiledModel", runtime.compiledModelAvailable())
        o.put("nnapi", android.os.Build.VERSION.SDK_INT >= 27)
        o.put("gpuDelegate", runtime.gpuDelegateAvailable())
        o.put("delegate", delegate)
        o.put("threads", threads)
        o.put("modelsDir", modelsDir(ctx).absolutePath)
        o.put("modelCount", listModels(ctx).size)
        runCatching {
            val cat = NpuPacks.catalog(ctx, allowNetwork = false)
            val dev = NpuPacks.device()
            o.put("npuDevice", dev.toJson())
            o.put("npuVendor", dev.vendor)
            o.put("npuHtp", dev.htp ?: JSONObject.NULL)
            o.put("npuPack", NpuPacks.installedPackForDevice(ctx, cat, dev)?.id ?: JSONObject.NULL)
            o.put("npuLibraryDir", NpuPacks.libraryDirForDevice(ctx, cat, dev)?.absolutePath ?: JSONObject.NULL)
            o.put("npuPackCount", NpuPacks.installedPacks(ctx).size)
        }
        return o.toString()
    }

    private fun npuLibraryDir(ctx: Context): File? = runCatching {
        NpuPacks.libraryDirForDevice(ctx, NpuPacks.catalog(ctx, allowNetwork = false), NpuPacks.device())
    }.getOrNull()

    private fun listModels(ctx: Context): List<File> =
        modelsDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".tflite") }?.sortedBy { it.name } ?: emptyList()

    private fun listJson(ctx: Context): String {
        val arr = org.json.JSONArray()
        for (f in listModels(ctx)) {
            val o = JSONObject()
            o.put("name", f.name)
            o.put("bytes", f.length())
            o.put("path", f.absolutePath)
            arr.put(o)
        }
        return JSONObject().put("key", "litert_infer")
            .put("modelsDir", modelsDir(ctx).absolutePath)
            .put("models", arr).toString()
    }

    private fun resolveModel(ctx: Context, name: String): File? {
        if (name.isBlank()) return null
        val direct = File(name)
        if (direct.isAbsolute && direct.isFile) return direct
        val inDir = File(modelsDir(ctx), name)
        if (inDir.isFile) return inDir
        // allow omitting the extension
        val withExt = File(modelsDir(ctx), if (name.endsWith(".tflite")) name else "$name.tflite")
        if (withExt.isFile) return withExt
        return null
    }

    private fun run(ctx: Context, parts: List<String>): ByteArray {
        val name = parts.getOrNull(1) ?: return """{"error":"model name required"}""".toByteArray()
        val f = resolveModel(ctx, name) ?: return """{"error":"model not found: $name","dir":"${modelsDir(ctx).absolutePath}"}""".toByteArray()
        val inputs = parts.getOrNull(2)?.split(",")?.mapNotNull { it.trim().toFloatOrNull() }
        val r = runtime.run(f, inputs, delegate, threads, ctx, npuLibraryDir(ctx))
        lastResult = r.outputs
        return r.toJson(name).toByteArray()
    }

    private fun bench(ctx: Context, parts: List<String>): ByteArray {
        val name = parts.getOrNull(1) ?: return """{"error":"model name required"}""".toByteArray()
        val n = (parts.getOrNull(2)?.toIntOrNull() ?: 10).coerceIn(1, 200)
        val f = resolveModel(ctx, name) ?: return """{"error":"model not found: $name"}""".toByteArray()
        val r = runtime.bench(f, n, delegate, threads, ctx, npuLibraryDir(ctx))
        if (r.outputs.isNotEmpty()) lastResult = r.outputs
        OhlLog.i("litert", "bench $name: ${"%.2f".format(r.meanMs)} ms mean over $n runs (${r.delegate})")
        return r.toJson(name).toByteArray()
    }

    private fun benchAll(ctx: Context): ByteArray {
        val arr = org.json.JSONArray()
        val lib = npuLibraryDir(ctx)
        for (f in listModels(ctx)) {
            val r = runtime.bench(f, 5, delegate, threads, ctx, lib)
            arr.put(JSONObject(r.toJson(f.name)))
        }
        return JSONObject().put("key", "litert_infer").put("results", arr).toString().toByteArray()
    }

    /**
     * Strict NPU probe with the bundled add.tflite. No CPU fallback: a success line means
     * the downloaded dispatch/compiler plugin and vendor runtime actually initialised.
     */
    private fun probe(ctx: Context, parts: List<String>): ByteArray {
        val name = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "add.tflite"
        var f = resolveModel(ctx, name)
        if (f == null && name == "add.tflite") {
            val seed = File(modelsDir(ctx), "add.tflite")
            seed.parentFile?.mkdirs()
            runCatching {
                ctx.assets.open("add.tflite").use { input -> seed.outputStream().use { input.copyTo(it) } }
            }
            f = seed.takeIf { it.isFile }
        }
        if (f == null) return """{"error":"model not found","name":"$name"}""".toByteArray()
        val lib = npuLibraryDir(ctx)
        val r = runtime.probeNpu(ctx, f, lib)
        val o = JSONObject(r.toJson(f.name))
        o.put("key", "litert_npu_probe")
        o.put("ok", r.error == null)
        o.put("libraryDir", lib?.absolutePath ?: JSONObject.NULL)
        if (lib == null) o.put("hint", "Install a delegate pack for this SoC first (ADVANCED → ACCELERATORS).")
        OhlLog.i("litert", "npu probe ${if (r.error == null) "ok" else "failed"}: ${r.delegate} ${r.error ?: ""}")
        return o.toString().toByteArray()
    }
}

object LiteRtRegistrar {
    fun registerAll() {
        ModuleRegistry.register(LiteRtModule())
    }
}
