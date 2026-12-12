package com.openhwlab.modules

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.OhlLog
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 0x16 Speech-to-text - the system speech recognizer, scriptable from a shell.
 *
 * Ops (text):
 *   info                       - engine availability, language, last result
 *   listen [ms] [lang]         - one utterance; returns transcript + confidence
 *   stop                       - cancel the current utterance
 *
 * The recognizer must be created on the main looper, so [execute] posts the session there
 * and waits on a latch from the socket worker thread. The foreground service already holds
 * the microphone type while RECORD_AUDIO is granted.
 */
class SpeechToTextModule : HardwareModule {
    override val id: Byte = 0x16
    override val key: String = "stt"
    override val displayName: String = "Speech to text"
    override val category: String = "Sensor"
    override val description: String =
        "System speech recognizer: capture one utterance and get text + confidence for voice " +
            "commands, dictation and hands-free experiments."
    override val requiresPermission: String? = Manifest.permission.RECORD_AUDIO
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)
    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var ready = false
    @Volatile private var sessionId = 0
    @Volatile private var lastText = ""
    @Volatile private var lastConfidence = 0f
    @Volatile private var lastLanguage = "en-US"
    @Volatile private var lastErrorText = ""
    @Volatile private var lastDurationMs = 0L
    @Volatile private var lastRms = 0f
    private val partials = ArrayList<String>()
    private val alternatives = ArrayList<String>()

    override fun isSupported(context: Context): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

    override fun start(context: Context): Boolean {
        if (!isSupported(context)) {
            lastError = "no speech recognition service available"
            return false
        }
        val app = context.applicationContext
        main.post { ensureRecognizer(app) }
        ready = true
        OhlLog.i("stt", "speech recognizer ready")
        return true
    }

    override fun stop() {
        sessionId++
        busy.set(false)
        main.post {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
        ready = false
    }

    override fun snapshot(): FloatArray = floatArrayOf(if (ready) 1f else 0f, lastConfidence)

    override fun execute(payload: ByteArray): ByteArray {
        val cmd = String(payload, Charsets.UTF_8).trim()
        return when {
            cmd.isEmpty() || cmd == "info" -> statusJson().toByteArray(Charsets.UTF_8)
            cmd == "stop" -> {
                stopUtterance()
                """{"key":"$key","stopped":true}""".toByteArray(Charsets.UTF_8)
            }
            cmd == "listen" || cmd.startsWith("listen ") ||
                cmd == "once" || cmd.startsWith("once ") ||
                cmd == "start" || cmd.startsWith("start ") -> listenJson(cmd).toByteArray(Charsets.UTF_8)
            else -> """{"error":"unknown command","cmds":["info","listen [ms] [lang]","stop"]}"""
                .toByteArray(Charsets.UTF_8)
        }
    }

    private fun permissionGranted(): Boolean {
        val ctx = AppCtx.get() ?: return false
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Create on the main looper only. */
    private fun ensureRecognizer(context: Context): SpeechRecognizer? {
        recognizer?.let { return it }
        val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        recognizer = r
        return r
    }

    private fun listenJson(cmd: String): String {
        val parts = cmd.split(Regex("\\s+"))
        val timeoutMs = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(1_000, 30_000) ?: 8_000
        val lang = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: lastLanguage
        if (!permissionGranted()) {
            lastErrorText = "RECORD_AUDIO not granted"
            return """{"key":"$key","error":"RECORD_AUDIO not granted","hint":"grant microphone permission in the app"}"""
        }
        val ctx = AppCtx.get() ?: return """{"key":"$key","error":"no context"}"""
        if (!busy.compareAndSet(false, true)) {
            return """{"key":"$key","error":"recognizer busy","hint":"wait or run stop"}"""
        }
        val id = ++sessionId
        lastText = ""
        lastConfidence = 0f
        lastErrorText = ""
        lastDurationMs = 0L
        lastLanguage = lang
        synchronized(partials) { partials.clear() }
        synchronized(alternatives) { alternatives.clear() }

        val started = System.currentTimeMillis()
        val latch = CountDownLatch(1)
        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { lastRms = rmsdB }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (id != sessionId) return
                val list = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
                synchronized(partials) {
                    for (s in list) {
                        if (s.isNotBlank() && partials.lastOrNull() != s) partials.add(s)
                    }
                    while (partials.size > 64) partials.removeAt(0)
                }
            }

            override fun onResults(results: Bundle?) {
                if (id != sessionId) return
                val list = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                lastText = list.firstOrNull().orEmpty()
                lastConfidence = scores?.firstOrNull() ?: 0f
                synchronized(alternatives) {
                    alternatives.clear()
                    alternatives.addAll(list.take(5))
                }
                latch.countDown()
            }

            override fun onError(error: Int) {
                if (id != sessionId) return
                lastErrorText = errorName(error)
                latch.countDown()
            }
        }

        main.post {
            if (id != sessionId) return@post
            val r = ensureRecognizer(ctx.applicationContext)
            if (r == null) {
                lastErrorText = "cannot create recognizer"
                latch.countDown()
                return@post
            }
            r.setRecognitionListener(listener)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                if (Build.VERSION.SDK_INT >= 23) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }
            try {
                r.startListening(intent)
            } catch (t: Throwable) {
                lastErrorText = t.message ?: "startListening failed"
                latch.countDown()
            }
        }

        val finished = runCatching { latch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        lastDurationMs = System.currentTimeMillis() - started
        if (!finished) {
            lastErrorText = "timeout after ${timeoutMs}ms"
            if (id == sessionId) {
                main.post { if (id == sessionId) runCatching { recognizer?.cancel() } }
            }
        }
        busy.set(false)
        val o = JSONObject()
            .put("key", key)
            .put("ok", finished && lastErrorText.isEmpty())
            .put("text", lastText)
            .put("confidence", lastConfidence.toDouble())
            .put("language", lang)
            .put("ms", lastDurationMs)
            .put("rms", lastRms.toDouble())
        if (lastErrorText.isNotEmpty()) o.put("error", lastErrorText)
        synchronized(alternatives) {
            val arr = JSONArray()
            alternatives.forEach { arr.put(it) }
            o.put("alternatives", arr)
        }
        synchronized(partials) {
            val arr = JSONArray()
            partials.takeLast(12).forEach { arr.put(it) }
            o.put("partials", arr)
        }
        return o.toString()
    }

    private fun stopUtterance() {
        sessionId++
        busy.set(false)
        main.post { runCatching { recognizer?.cancel() } }
    }

    private fun errorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "client error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "RECORD_AUDIO not granted"
        SpeechRecognizer.ERROR_NETWORK -> "network error"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
        SpeechRecognizer.ERROR_NO_MATCH -> "no speech match"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer busy"
        SpeechRecognizer.ERROR_SERVER -> "server error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech detected"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "too many requests"
        else -> "recognizer error $error"
    }

    override fun statusJson(): String {
        val ctx = AppCtx.get()
        val engines = runCatching {
            val c = ctx ?: return@runCatching 0
            c.packageManager.queryIntentServices(
                android.content.Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0
            ).size
        }.getOrDefault(0)
        val o = JSONObject()
            .put("key", key)
            .put("available", ctx?.let { isSupported(it) } ?: false)
            .put("ready", ready)
            .put("busy", busy.get())
            .put("engines", engines)
            .put("language", lastLanguage)
            .put("permissionGranted", permissionGranted())
            .put("lastText", lastText)
            .put("lastConfidence", lastConfidence.toDouble())
            .put("lastMs", lastDurationMs)
            .put("lastError", if (lastErrorText.isEmpty()) JSONObject.NULL else lastErrorText)
        synchronized(partials) {
            val arr = JSONArray()
            partials.takeLast(12).forEach { arr.put(it) }
            o.put("partials", arr)
        }
        return o.toString()
    }
}
