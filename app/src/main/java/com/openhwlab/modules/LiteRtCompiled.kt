package com.openhwlab.modules

import android.content.Context
import android.os.Build
import com.openhwlab.core.OhlLog
import java.io.File
import java.util.LinkedHashMap
import java.util.LinkedHashSet

/**
 * Reflection bridge to LiteRT 2.x `CompiledModel`.
 *
 * `CompiledModel` is the modern path: it selects CPU / GPU / NPU through the
 * `Accelerator` enum, and vendor runtimes are loaded from
 * `Environment.Option.DispatchLibraryDir` + `CompilerPluginLibraryDir`. That is what
 * makes an on-demand delegate pack usable without shipping a 100 MB blob in the APK.
 *
 * Reflection is deliberate: the APK still supports API 21 phones and the LiteRT AAR
 * declares minSdk 24. Nothing here is touched below API 24, and a missing class is
 * reported as "not available" instead of crashing.
 */
internal class LiteRtCompiled {

    data class Out(
        val outputs: FloatArray,
        val meanMs: Double,
        val minMs: Double,
        val maxMs: Double,
        val runs: Int,
        val delegate: String,
        val error: String? = null,
    )

    private val envClass: Class<*>? = runCatching {
        Class.forName("com.google.ai.edge.litert.Environment")
    }.getOrNull()

    private val modelClass: Class<*>? = runCatching {
        Class.forName("com.google.ai.edge.litert.CompiledModel")
    }.getOrNull()

    private val optsClass: Class<*>? = runCatching {
        Class.forName("com.google.ai.edge.litert.CompiledModel\$Options")
    }.getOrNull()

    private val accelClass: Class<*>? = runCatching {
        Class.forName("com.google.ai.edge.litert.Accelerator")
    }.getOrNull()

    private val bufferClass: Class<*>? = runCatching {
        Class.forName("com.google.ai.edge.litert.TensorBuffer")
    }.getOrNull()

    fun available(): Boolean =
        Build.VERSION.SDK_INT >= 24 &&
            envClass != null && modelClass != null && optsClass != null &&
            accelClass != null && bufferClass != null

    fun acceleratorNames(): List<String> =
        accelClass?.enumConstants?.mapNotNull { (it as? Enum<*>)?.name } ?: emptyList()

    /**
     * Run [model] with the requested accelerator. Tries the requested order and falls
     * back exactly as reported in [Out.delegate]; never pretends a fallback was an NPU.
     */
    fun run(
        ctx: Context?,
        model: File,
        values: List<Float>?,
        requested: String,
        threads: Int,
        libraryDir: File?,
        runs: Int = 1,
        strict: Boolean = false,
    ): Out {
        if (!available()) return Out(FloatArray(0), 0.0, 0.0, 0.0, 0, "none", "LiteRT 2.x compiled model unavailable (API ${Build.VERSION.SDK_INT})")
        if (!model.isFile) return Out(FloatArray(0), 0.0, 0.0, 0.0, 0, "none", "model not found")

        val order = when (requested.lowercase()) {
            "npu" -> listOf("NPU", "GPU", "CPU")
            "gpu" -> listOf("GPU", "CPU")
            "cpu" -> listOf("CPU")
            else -> listOf("CPU")
        }
        var lastError = ""
        for ((index, accel) in order.withIndex()) {
            val attempt = runCatching {
                attempt(ctx, model, values, accel, threads, libraryDir, runs, strict)
            }
            val out = attempt.getOrNull()
            if (out != null && out.error == null) {
                val label = when {
                    index == 0 -> accel.lowercase()
                    else -> "${accel.lowercase()} (fallback from ${order[0].lowercase()})"
                }
                return out.copy(delegate = label)
            }
            lastError = out?.error ?: rootMessage(attempt.exceptionOrNull())
            if (strict) break
            OhlLog.i("litert", "compiled $accel attempt failed: $lastError")
        }
        return Out(FloatArray(0), 0.0, 0.0, 0.0, 0, requested, lastError.ifBlank { "accelerator failed" })
    }

    private fun attempt(
        ctx: Context?,
        model: File,
        values: List<Float>?,
        accelName: String,
        threads: Int,
        libraryDir: File?,
        runs: Int,
        strict: Boolean,
    ): Out {
        val env = createEnvironment(ctx, libraryDir) ?: throw IllegalStateException("Environment.create failed")
        var compiled: Any? = null
        try {
            val accel = accelClass!!.enumConstants
                .firstOrNull { (it as? Enum<*>)?.name == accelName }
                ?: throw IllegalStateException("accelerator $accelName missing")

            val optsCls = optsClass ?: throw IllegalStateException("Options missing")
            val modelCls = modelClass ?: throw IllegalStateException("CompiledModel missing")
            val envCls = envClass ?: throw IllegalStateException("Environment missing")
            val options = optsCls.getConstructor(Set::class.java)
                .newInstance(LinkedHashSet<Any>().apply { add(accel) })
            runCatching {
                val cpuClass = Class.forName("com.google.ai.edge.litert.CompiledModel\$CpuOptions")
                val cpu = cpuClass.getConstructor(
                    Integer::class.java, Integer::class.java, String::class.java
                ).newInstance(threads.coerceIn(1, 16), null, null)
                optsCls.getMethod("setCpuOptions", cpuClass).invoke(options, cpu)
            }
            if (strict) {
                runCatching { optsCls.getMethod("disableAutoFallbackToCpu").invoke(options) }
            }

            val create = modelCls.getMethod(
                "create", String::class.java, optsCls, envCls
            )
            compiled = create.invoke(null, model.absolutePath, options, env)

            val createInputs = modelCls.getMethod("createInputBuffers")
            @Suppress("UNCHECKED_CAST")
            val inputs = createInputs.invoke(compiled) as List<Any>
            fillInputs(inputs, values)

            val runList = modelCls.getMethod("run", List::class.java)

            // Warm-up: delegate init / shader / HTP graph compile happens here.
            @Suppress("UNCHECKED_CAST")
            val firstOut = runList.invoke(compiled, inputs) as List<Any>

            val times = DoubleArray(runs.coerceAtLeast(1))
            var outs: List<Any> = firstOut
            for (i in times.indices) {
                fillInputs(inputs, values)
                val t0 = System.nanoTime()
                @Suppress("UNCHECKED_CAST")
                outs = runList.invoke(compiled, inputs) as List<Any>
                times[i] = (System.nanoTime() - t0) / 1e6
            }
            val floats = readOutputs(outs)
            return Out(
                outputs = floats,
                meanMs = times.average(),
                minMs = times.min(),
                maxMs = times.max(),
                runs = times.size,
                delegate = accelName.lowercase(),
                error = null
            )
        } finally {
            runCatching { compiled?.let { modelClass!!.getMethod("close").invoke(it) } }
            runCatching { envClass!!.getMethod("close").invoke(env) }
        }
    }

    private fun createEnvironment(ctx: Context?, libraryDir: File?): Any? {
        val options = LinkedHashMap<Any, String>()
        if (libraryDir != null && libraryDir.isDirectory) {
            val optionClass = Class.forName("com.google.ai.edge.litert.Environment\$Option")
            for (name in listOf("DispatchLibraryDir", "CompilerPluginLibraryDir")) {
                val option = optionClass.enumConstants.firstOrNull { (it as? Enum<*>)?.name == name }
                if (option != null) options[option] = libraryDir.absolutePath
            }
        }
        val createWithCtx = runCatching {
            envClass!!.getMethod("create", Context::class.java, Map::class.java)
                .invoke(null, ctx, options)
        }.getOrNull()
        if (createWithCtx != null) return createWithCtx
        return runCatching {
            envClass!!.getMethod("create", Map::class.java).invoke(null, options)
        }.getOrNull()
    }

    private fun fillInputs(inputs: List<Any>, values: List<Float>?) {
        val read = bufferClass!!.getMethod("readFloat")
        val write = bufferClass.getMethod("writeFloat", FloatArray::class.java)
        for ((index, buffer) in inputs.withIndex()) {
            val existing = runCatching { read.invoke(buffer) as FloatArray }.getOrNull()
            val n = existing?.size ?: values?.size ?: 0
            if (n <= 0) continue
            // Multi-input models get the same list; the first input usually carries the data.
            val arr = FloatArray(n) { i -> values?.getOrNull(i) ?: (0.001f * index * i) }
            write.invoke(buffer, arr)
        }
    }

    private fun readOutputs(outs: List<Any>): FloatArray {
        val read = bufferClass!!.getMethod("readFloat")
        val all = ArrayList<Float>()
        for (b in outs) {
            val a = runCatching { read.invoke(b) as FloatArray }.getOrNull() ?: continue
            for (v in a) all.add(v)
        }
        return all.toFloatArray()
    }

    private fun rootMessage(t: Throwable?): String {
        var e = t
        while (e?.cause != null && e.cause !== e) e = e.cause
        return e?.message ?: t?.javaClass?.simpleName ?: "unknown"
    }
}
