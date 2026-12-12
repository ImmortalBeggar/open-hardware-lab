package com.openhwlab.modules

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.FileIo
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import com.openhwlab.core.OhlLog
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 0x0A Audio DSP - the phone's dedicated audio silicon, scriptable from a shell.
 *
 * Ops (text):
 *   info                      - sample rates, buffer size, mic availability
 *   rms [ms]                  - capture and compute RMS / peak / dBFS
 *   fft [ms]                  - capture and return a 32-band log power spectrum
 *   tone <freq> [ms]          - play a sine (supports ultrasonic up to sr/2)
 *   chirp <f0> <f1> [ms]      - sweep, for Doppler / sonar experiments
 *   record <ms> [rate]        - capture a WAV file, pull it with `ohl.py pull <path>`
 *   stop                      - stop playback
 */
class AudioDspModule : HardwareModule {
    override val id: Byte = 0x0A
    override val key: String = "audio_dsp"
    override val displayName: String = "Audio DSP (mic capture / tone / chirp)"
    override val category: String = "Compute"
    override val description: String =
        "Raw audio in/out: RMS, FFT spectrum, sine tones and chirps (incl. ultrasonic) for acoustic " +
            "interferometry, Doppler sonar and noise-entropy experiments."
    override val requiresPermission: String? = "android.permission.RECORD_AUDIO"
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    @Volatile private var lastResult: FloatArray = FloatArray(0)
    private val playing = AtomicBoolean(false)
    private val playExec = Executors.newSingleThreadExecutor { r -> Thread(r, "ohl-audio").apply { isDaemon = true } }
    @Volatile private var track: AudioTrack? = null

    override fun isSupported(context: Context): Boolean = true

    override fun start(context: Context): Boolean {
        val sr = preferredSampleRate(context)
        OhlLog.i("audio", "audio_dsp ready, sampleRate=$sr")
        return true
    }

    override fun stop() {
        stopPlayback()
        lastResult = FloatArray(0)
    }

    override fun snapshot(): FloatArray = lastResult

    /** UNPROCESSED (raw) is API 24+; fall back to MIC, and to UNPROCESSED failure. */
    private fun newRecord(sr: Int, bufSize: Int): AudioRecord {
        val sources = if (Build.VERSION.SDK_INT >= 24) {
            intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        } else {
            intArrayOf(MediaRecorder.AudioSource.MIC)
        }
        for (src in sources) {
            val r = AudioRecord(src, sr, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, bufSize)
            if (r.state == AudioRecord.STATE_INITIALIZED) return r
            runCatching { r.release() }
        }
        // Let the caller detect the failed state and report a clean error.
        return AudioRecord(MediaRecorder.AudioSource.MIC, sr,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
    }

    private fun preferredSampleRate(ctx: Context): Int {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val native = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        return when (native) {
            44100, 48000, 96000, 192000 -> native
            else -> 48000
        }
    }

    override fun execute(payload: ByteArray): ByteArray {
        val cmd = String(payload, Charsets.UTF_8).trim()
        val parts = cmd.split(Regex("\\s+"))
        return try {
            when {
                cmd.isEmpty() || parts[0] == "info" -> infoJson().toByteArray()
                parts[0] == "rms" -> {
                    val ms = parts.getOrNull(1)?.toIntOrNull() ?: 500
                    capture(ms, fft = false).toByteArray()
                }
                parts[0] == "fft" -> {
                    val ms = parts.getOrNull(1)?.toIntOrNull() ?: 500
                    capture(ms, fft = true).toByteArray()
                }
                parts[0] == "tone" -> {
                    val f = parts.getOrNull(1)?.toDoubleOrNull() ?: error("freq required")
                    val ms = parts.getOrNull(2)?.toIntOrNull() ?: 500
                    playTone(f, f, ms, sweep = false)
                }
                parts[0] == "chirp" -> {
                    val f0 = parts.getOrNull(1)?.toDoubleOrNull() ?: 18000.0
                    val f1 = parts.getOrNull(2)?.toDoubleOrNull() ?: 22000.0
                    val ms = parts.getOrNull(3)?.toIntOrNull() ?: 600
                    playTone(f0, f1, ms, sweep = true)
                }
                parts[0] == "record" -> {
                    val ms = parts.getOrNull(1)?.toIntOrNull() ?: 2000
                    recordWav(ms)
                }
                parts[0] == "stop" -> { stopPlayback(); """{"key":"audio_dsp","playing":false}""".toByteArray() }
                else -> """{"error":"unknown command","cmds":["info","rms ms","fft ms","tone f ms","chirp f0 f1 ms","stop"]}""".toByteArray()
            }
        } catch (t: Throwable) {
            lastError = t.message
            """{"error":"${t.message}"}""".toByteArray()
        }
    }

    /**
     * Record mono 16-bit PCM into a WAV file in the daemon output dir.
     * Duration is capped at 60s so a shell cannot fill storage accidentally.
     */
    private fun recordWav(ms: Int): ByteArray {
        val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
        if (!hasPermission(ctx, android.Manifest.permission.RECORD_AUDIO)) {
            return """{"error":"RECORD_AUDIO permission not granted"}""".toByteArray()
        }
        val sr = preferredSampleRate(ctx)
        val total = (sr * (ms.coerceIn(50, 60000) / 1000.0)).toInt().coerceAtLeast(512)
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .let { if (it > 0) it else 4096 }
        val rec = newRecord(sr, maxOf(minBuf, 8192))
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return """{"error":"AudioRecord init failed"}""".toByteArray()
        }
        val samples = ShortArray(total)
        return try {
            rec.startRecording()
            var got = 0
            while (got < total) {
                val n = rec.read(samples, got, total - got)
                if (n <= 0) break
                got += n
            }
            val written = if (got == total) samples else samples.copyOf(got)
            val f = FileIo.writeWav(FileIo.outDir(ctx), written, sr)
            lastResult = FloatArray(0)
            var peak = 0
            for (v in written) {
                val a = if (v < 0) -v.toInt() else v.toInt()
                if (a > peak) peak = a
            }
            val silent = peak == 0
            if (silent) {
                OhlLog.i("audio", "recorded ${"%.1f".format(got * 1000.0 / sr)}s but SILENT: " +
                    "microphone blocked (missing foregroundServiceType=microphone or permission)")
            } else {
                OhlLog.i("audio", "recorded ${"%.1f".format(got * 1000.0 / sr)}s peak=$peak -> ${f.name}")
            }
            """{"key":"audio_dsp","path":"${f.absolutePath}","bytes":${f.length()},"samples":$got,"sampleRate":$sr,"seconds":${"%.3f".format(got.toDouble() / sr)},"peak":$peak,"silent":$silent}"""
                .toByteArray()
        } catch (t: Throwable) {
            lastError = t.message
            OhlLog.i("audio", "record failed: ${t.message}")
            """{"error":"${t.message}"}""".toByteArray()
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun infoJson(): String {
        val ctx = AppCtx.get()
        val sr = ctx?.let { preferredSampleRate(it) } ?: 48000
        val minBuf = runCatching {
            AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        }.getOrDefault(-1)
        val canRecord = ctx != null && hasPermission(ctx, android.Manifest.permission.RECORD_AUDIO)
        return "{\"key\":\"audio_dsp\",\"sampleRate\":$sr,\"minBufferBytes\":$minBuf," +
            "\"canRecord\":$canRecord,\"maxToneHz\":${sr / 2},\"playing\":${playing.get()}}"
    }

    /** Capture PCM and compute RMS/peak/dBFS (+ optional band spectrum). */
    private fun capture(ms: Int, fft: Boolean): String {
        val ctx = AppCtx.get() ?: error("no context")
        if (!hasPermission(ctx, android.Manifest.permission.RECORD_AUDIO)) {
            return """{"error":"RECORD_AUDIO permission not granted — enable it for the app"}"""
        }
        val sr = preferredSampleRate(ctx)
        val target = (sr * (ms.coerceIn(50, 3000) / 1000.0)).toInt()
        val n = Integer.highestOneBit(target.coerceIn(512, 16384))
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf, n * 2)
        val rec = newRecord(sr, bufSize)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return """{"error":"AudioRecord init failed"}"""
        }
        val samples = ShortArray(n)
        val t0 = System.nanoTime()
        try {
            rec.startRecording()
            var got = 0
            while (got < n) {
                val r = rec.read(samples, got, n - got)
                if (r <= 0) break
                got += r
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        val secs = (System.nanoTime() - t0) / 1e9

        var sum = 0.0
        var peak = 0
        val x = DoubleArray(n)
        for (i in 0 until n) {
            val v = samples[i].toDouble() / 32768.0
            x[i] = v
            sum += v * v
            val a = kotlin.math.abs(samples[i].toInt())
            if (a > peak) peak = a
        }
        val rms = sqrt(sum / n)
        val dbfs = if (rms > 1e-9) 20 * kotlin.math.log10(rms) else -120.0
        lastResult = floatArrayOf(rms.toFloat(), (peak / 32768f), dbfs.toFloat())

        return if (!fft) {
            "{\"key\":\"audio_dsp\",\"samples\":$n,\"seconds\":${"%.4f".format(secs)}," +
                "\"rms\":${"%.6f".format(rms)},\"peak\":${"%.4f".format(peak / 32768.0)}," +
                "\"dbfs\":${"%.2f".format(dbfs)}}"
        } else {
            val bands = spectrum(x, 32)
            lastResult = FloatArray(bands.size) { bands[it].toFloat() }
            val list = bands.joinToString(",") { "%.1f".format(it) }
            "{\"key\":\"audio_dsp\",\"samples\":$n,\"sampleRate\":$sr," +
                "\"rms\":${"%.6f".format(rms)},\"dbfs\":${"%.2f".format(dbfs)}," +
                "\"bandCount\":${bands.size},\"bandsDb\":[$list]}"
        }
    }

    /** Naive DFT on log-spaced bands - cheap enough for 32 bins and avoids extra deps. */
    private fun spectrum(x: DoubleArray, bands: Int): DoubleArray {
        val n = x.size
        val out = DoubleArray(bands) { -120.0 }
        val binLo = 1
        val binHi = n / 2 - 1
        for (b in 0 until bands) {
            val lo = (binLo * Math.pow(binHi.toDouble() / binLo, b.toDouble() / bands)).toInt().coerceAtLeast(1)
            val hi = (binLo * Math.pow(binHi.toDouble() / binLo, (b + 1.0) / bands)).toInt().coerceAtLeast(lo + 1)
            var power = 0.0
            var bins = 0
            var k = lo
            val step = maxOf(1, (hi - lo) / 8) // sample a few bins per band, not all
            while (k < hi && k < binHi) {
                var re = 0.0
                var im = 0.0
                // Use a decimated window to keep this O(n * bins) small
                var i = 0
                while (i < n) {
                    val ang = 2.0 * PI * k * i / n
                    re += x[i] * cos(ang)
                    im -= x[i] * sin(ang)
                    i += 8
                }
                power += re * re + im * im
                bins++
                k += step
            }
            if (bins > 0) {
                val p = power / bins
                out[b] = if (p > 1e-12) 10 * (ln(p) / ln(10.0)) else -120.0
            }
        }
        return out
    }

    private fun playTone(f0: Double, f1: Double, ms: Int, sweep: Boolean): ByteArray {
        if (playing.getAndSet(true)) return """{"error":"already playing"}""".toByteArray()
        val ctx = AppCtx.get()
        val sr = ctx?.let { preferredSampleRate(it) } ?: 48000
        val fMax = sr / 2.0
        val a = f0.coerceIn(20.0, fMax)
        val b = f1.coerceIn(20.0, fMax)
        val dur = ms.coerceIn(20, 10000)
        val total = (sr * dur / 1000.0).toInt().coerceAtLeast(64)

        playExec.execute {
            var tr: AudioTrack? = null
            try {
                val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val size = maxOf(minBuf, total * 2)
                tr = AudioTrack(
                    AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM
                )
                track = tr
                val pcm = ShortArray(total)
                var phase = 0.0
                for (i in 0 until total) {
                    val frac = i.toDouble() / total
                    val f = if (sweep) a + (b - a) * frac else a
                    phase += 2.0 * PI * f / sr
                    if (phase > 2.0 * PI) phase -= 2.0 * PI
                    // short fade in/out to avoid clicks
                    val edge = minOf(i, total - i)
                    val fade = minOf(1.0, edge / (sr * 0.005))
                    pcm[i] = (sin(phase) * 0.35 * fade * 32767).toInt().toShort()
                }
                tr.play()
                var off = 0
                while (off < total) {
                    val w = tr.write(pcm, off, minOf(2048, total - off))
                    if (w <= 0) break
                    off += w
                }
                runCatching { tr.stop() }
                OhlLog.i("audio", "played ${"%.0f".format(a)}..${"%.0f".format(b)} Hz for ${dur}ms")
            } catch (t: Throwable) {
                lastError = t.message
                OhlLog.i("audio", "playback failed: ${t.message}")
            } finally {
                runCatching { tr?.release() }
                track = null
                playing.set(false)
            }
        }
        return ("{\"key\":\"audio_dsp\",\"playing\":true,\"f0\":$a,\"f1\":$b,\"ms\":$dur,\"sampleRate\":$sr}")
            .toByteArray()
    }

    private fun stopPlayback() {
        runCatching { track?.stop() }
        playing.set(false)
    }
}

object AudioRegistrar {
    fun registerAll() {
        ModuleRegistry.register(AudioDspModule())
    }
}
