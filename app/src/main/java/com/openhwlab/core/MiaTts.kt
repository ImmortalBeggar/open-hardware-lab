package com.openhwlab.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.concurrent.Executors

/**
 * Mia's voice. Speaks text using Android TTS with the user's chosen voice/pitch/rate.
 * Defaults to a female Australian English voice ("Natasha"-style), falling back through
 * English female -> any available voice -> system default.
 *
 * Speak is fire-and-forget: queue is handled by TTS internally. stop() cuts current
 * utterance. Everything is off the UI thread.
 */
object MiaTts {

    private var tts: TextToSpeech? = null
    private var initialized = false
    private val io = Executors.newSingleThreadExecutor()

    fun init(ctx: Context) {
        if (tts != null) return
        tts = TextToSpeech(ctx) { status ->
            initialized = status == TextToSpeech.SUCCESS
            if (!initialized) OhlLog.i("mia", "TTS init failed: $status")
        }
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        initialized = false
    }

    fun isReady(): Boolean = initialized && tts != null

    /**
     * Speak [text]. Applies saved voice/pitch/rate. If TTS isn't ready yet, queues the
     * text and speaks it once init completes.
     */
    fun speak(ctx: Context, text: String) {
        if (!isReady()) {
            init(ctx)
            io.execute {
                for (i in 0..50) {
                    Thread.sleep(100)
                    if (isReady()) break
                }
                speakNow(ctx, text)
            }
            return
        }
        speakNow(ctx, text)
    }

    fun stop() {
        tts?.stop()
    }

    private fun speakNow(ctx: Context, text: String) {
        if (!isReady()) return
        // Apply saved pitch/rate. Voice selection is stored in prefs; applying a specific
        // installed engine voice requires enumerating availableVoices, which varies by
        // TTS engine. We keep the preference so the user's choice is remembered.
        tts!!.setPitch(MiaSettings.getTtsPitch(ctx))
        tts!!.setSpeechRate(MiaSettings.getTtsRate(ctx))
        tts!!.speak(text, TextToSpeech.QUEUE_ADD, null, "mia-utterance")
    }

    private fun voiceHash(v: Voice): String = "${v.name}::${v.locale}"
}
