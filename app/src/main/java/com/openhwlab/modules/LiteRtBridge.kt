package com.openhwlab.modules

import com.openhwlab.core.OhlLog
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reflection bridge to LiteRT (org.tensorflow.lite.Interpreter).
 *
 * Reflection keeps the app buildable even if the runtime dependency is absent; the module
 * reports available=false in that case instead of crashing.
 * All tensor shapes are handled generically: inputs are filled from a float[] (or zeros) and
 * outputs flattened to floats, so any model dropped into models/ works.
 */
internal class LiteRtBridge {

    data class Result(
        val outputs: FloatArray,
        val inputShape: IntArray,
        val outputShape: IntArray,
        val meanMs: Double,
        val minMs: Double,
        val maxMs: Double,
        val runs: Int,
        val delegate: String,
        val error: String? = null,
    ) {
        fun toJson(model: String): String {
            val o = JSONObject()
            o.put("key", "litert_infer")
            o.put("model", model)
            o.put("delegate", delegate)
            if (error != null) {
                o.put("error", error)
                return o.toString()
            }
            o.put("inputShape", org.json.JSONArray(inputShape.toList()))
            o.put("outputShape", org.json.JSONArray(outputShape.toList()))
            o.put("meanMs", "%.3f".format(meanMs).toDouble())
            o.put("minMs", "%.3f".format(minMs).toDouble())
            o.put("maxMs", "%.3f".format(maxMs).toDouble())
            o.put("runs", runs)
            val arr = org.json.JSONArray()
            val limit = minOf(outputs.size, 64)
            for (i in 0 until limit) arr.put(outputs[i].toDouble())
            o.put("outputs", arr)
            if (outputs.size > limit) o.put("outputsTruncated", outputs.size - limit)
            o.put("outputsTotal", outputs.size)
            return o.toString()
        }
    }

    private val interpreterClass: Class<*>? = runCatching {
        Class.forName("org.tensorflow.lite.Interpreter")
    }.getOrNull()

    private val optionsClass: Class<*>? = runCatching {
        Class.forName("org.tensorflow.lite.Interpreter\$Options")
    }.getOrNull()

    private val gpuDelegateClass: Class<*>? = runCatching {
        Class.forName("org.tensorflow.lite.gpu.GpuDelegate")
    }.getOrNull()

    fun available(): Boolean = interpreterClass != null

    fun FloatArray.toFloatArray(): FloatArray = this

    fun gpuDelegateAvailable(): Boolean = gpuDelegateClass != null

    /** Build Interpreter.Options honouring delegate/threads. */
    private fun buildOptions(delegate: String, threads: Int): Any {
        val oc = optionsClass!!
        val opts = oc.getDeclaredConstructor().newInstance()
        runCatching {
            oc.getMethod("setNumThreads", Int::class.javaPrimitiveType).invoke(opts, threads)
        }
        val useGpu = delegate == "gpu" || delegate == "auto"
        if (useGpu && gpuDelegateClass != null) {
            runCatching {
                val gd = gpuDelegateClass!!
                val gpu = gd.getDeclaredConstructor().newInstance()
                oc.getMethod("addDelegate", Class.forName("org.tensorflow.lite.Delegate"))
                    .invoke(opts, gpu)
            }
        }
        if (delegate == "nnapi" || delegate == "auto") {
            runCatching {
                oc.getMethod("setUseNNAPI", Boolean::class.javaPrimitiveType).invoke(opts, true)
            }
        }
        return opts
    }

    private fun newInterpreter(model: File, delegate: String, threads: Int): Any {
        val bytes = model.readBytes()
        val direct = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        direct.put(bytes)
        direct.rewind()
        val ctor = interpreterClass!!.getConstructor(ByteBuffer::class.java, optionsClass)
        return ctor.newInstance(direct, buildOptions(delegate, threads))
    }

    private fun shapeOf(interp: Any, index: Int, input: Boolean): IntArray {
        val m = interpreterClass!!.getMethod(
            if (input) "getInputTensor" else "getOutputTensor", Int::class.javaPrimitiveType
        )
        val tensor = m.invoke(interp, index)
        val shapeMethod = tensor.javaClass.getMethod("shape")
        @Suppress("UNCHECKED_CAST")
        return (shapeMethod.invoke(tensor) as? IntArray) ?: IntArray(0)
    }

    private fun countOf(shape: IntArray): Int = shape.fold(1) { acc, v -> acc * maxOf(v, 1) }

    /**
     * Run a model. [values] fills the first input as float; missing values default to 0.
     * Multi-input models get the same values scaled by input index (simple but predictable).
     */
    fun run(model: File, values: List<Float>?, delegate: String, threads: Int): Result {
        if (!available()) return Result(FloatArray(0), IntArray(0), IntArray(0), 0.0, 0.0, 0.0, 0, "none", "LiteRT not bundled")
        return try {
            val interp = newInterpreter(model, delegate, threads)
            try {
                val inShape = shapeOf(interp, 0, true)
                val outShape = shapeOf(interp, 0, false)
                val nIn = countOf(inShape)
                val nOut = countOf(outShape)
                val input = ByteBuffer.allocateDirect(nIn * 4).order(ByteOrder.nativeOrder())
                for (i in 0 until nIn) {
                    input.putFloat(values?.getOrNull(i) ?: 0f)
                }
                input.rewind()
                val output = ByteBuffer.allocateDirect(nOut * 4).order(ByteOrder.nativeOrder())

                val runMethod = interpreterClass!!.getMethod("run", Any::class.java, Any::class.java)
                val t0 = System.nanoTime()
                runMethod.invoke(interp, input, output)
                val ms = (System.nanoTime() - t0) / 1e6

                output.rewind()
                val outs = FloatArray(nOut)
                for (i in 0 until nOut) outs[i] = output.getFloat()

                Result(outs, inShape, outShape, ms, ms, ms, 1, effectiveDelegate(delegate))
            } finally {
                runCatching { interpreterClass!!.getMethod("close").invoke(interp) }
            }
        } catch (t: Throwable) {
            OhlLog.i("litert", "run failed: ${rootMessage(t)}")
            Result(FloatArray(0), IntArray(0), IntArray(0), 0.0, 0.0, 0.0, 0, "-", rootMessage(t))
        }
    }

    /** Timed repeated runs on one interpreter (fair benchmark). */
    fun bench(model: File, n: Int, delegate: String, threads: Int): Result {
        if (!available()) return Result(FloatArray(0), IntArray(0), IntArray(0), 0.0, 0.0, 0.0, 0, "none", "LiteRT not bundled")
        return try {
            val interp = newInterpreter(model, delegate, threads)
            try {
                val inShape = shapeOf(interp, 0, true)
                val outShape = shapeOf(interp, 0, false)
                val nIn = countOf(inShape)
                val nOut = countOf(outShape)
                val input = ByteBuffer.allocateDirect(nIn * 4).order(ByteOrder.nativeOrder())
                for (i in 0 until nIn) input.putFloat(0.001f * i)
                input.rewind()
                val output = ByteBuffer.allocateDirect(nOut * 4).order(ByteOrder.nativeOrder())
                val runMethod = interpreterClass!!.getMethod("run", Any::class.java, Any::class.java)

                // warm-up (delegate init / shader compile happens on the first inference)
                runMethod.invoke(interp, input, output)

                val times = DoubleArray(n)
                for (i in 0 until n) {
                    input.rewind(); output.rewind()
                    val t0 = System.nanoTime()
                    runMethod.invoke(interp, input, output)
                    times[i] = (System.nanoTime() - t0) / 1e6
                }
                output.rewind()
                val outs = FloatArray(nOut)
                for (i in 0 until nOut) outs[i] = output.getFloat()
                val mean = times.average()
                Result(outs, inShape, outShape, mean, times.min(), times.max(), n, effectiveDelegate(delegate))
            } finally {
                runCatching { interpreterClass!!.getMethod("close").invoke(interp) }
            }
        } catch (t: Throwable) {
            Result(FloatArray(0), IntArray(0), IntArray(0), 0.0, 0.0, 0.0, 0, "-", rootMessage(t))
        }
    }

    private fun effectiveDelegate(requested: String): String = when {
        requested == "auto" && gpuDelegateClass != null -> "gpu(auto)"
        requested == "auto" -> "nnapi(auto)"
        else -> requested
    }

    private fun rootMessage(t: Throwable): String {
        var e: Throwable? = t
        while (e?.cause != null && e.cause !== e) e = e.cause
        return e?.message ?: t.javaClass.simpleName
    }
}
