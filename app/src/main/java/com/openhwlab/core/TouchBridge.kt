package com.openhwlab.core

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Global touch + hardware button capture without root.
 *
 * Two very different things live here because Android treats them differently:
 *
 *  - Buttons: an accessibility service with FLAG_REQUEST_FILTER_KEY_EVENTS sees every key
 *    event and returns false to pass it on, so nothing breaks while we watch.
 *  - Digitizer positions: the only non-root path is FLAG_SEND_MOTION_EVENTS +
 *    setMotionEventSources(SOURCE_TOUCHSCREEN). That hands us real multi-touch samples but
 *    the touches stop reaching apps, so it is strictly opt-in, time limited, and reversed
 *    by [applyCaptureMode] the moment it expires or the user runs `touch off`.
 *
 * Everything is a bounded ring buffer; sampling never blocks the sensor thread.
 */
object TouchBridge {
    const val MAX_EVENTS = 2000
    const val MAX_KEYS = 500
    const val MAX_CAPTURE_SECONDS = 900

    private val lock = ReentrantLock()
    private val more = lock.newCondition()
    private val events = ArrayDeque<JSONObject>(MAX_EVENTS)
    private val keys = ArrayDeque<JSONObject>(MAX_KEYS)

    private var seq = 0L
    private var keySeq = 0L
    private var totalEvents = 0L
    private var totalKeys = 0L
    private var downs = 0L
    private var ups = 0L
    private var cancels = 0L
    private var maxPointers = 0

    @Volatile private var service: TouchAccessibilityService? = null
    @Volatile private var captureUntil = 0L
    @Volatile private var captureRequested = false
    @Volatile private var lastError: String? = null

    fun attach(s: TouchAccessibilityService) {
        service = s
        s.scheduleCaptureExpiry()
        if (captureRequested) applyCaptureMode(true)
        OhlLog.i("touch", "accessibility service connected")
    }

    fun detach(s: TouchAccessibilityService) {
        if (service === s) service = null
        captureUntil = 0L
        captureRequested = false
        more.signalAll()
        OhlLog.i("touch", "accessibility service disconnected")
    }

    /* ---------------- status ---------------- */

    fun accessibilityEnabled(ctx: Context): Boolean {
        val flat = runCatching {
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull() ?: return false
        val needle = "${ctx.packageName}/${TouchAccessibilityService::class.java.name}"
        return flat.split(':').any { it.equals(needle, ignoreCase = true) }
    }

    fun connected(): Boolean = service != null

    fun captureActive(): Boolean = connected() && SystemClock.elapsedRealtime() < captureUntil

    fun captureLeftMs(): Long {
        val left = captureUntil - SystemClock.elapsedRealtime()
        return if (connected() && left > 0) left else 0L
    }

    fun motionSupported(): Boolean = Build.VERSION.SDK_INT >= 31

    fun error(): String? = lastError

    /* ---------------- capture control ---------------- */

    /**
     * Turn raw digitizer capture on for [seconds] (clamped). Returns 0 on success, or a
     * negative code when the accessibility service is not running / the API is too old.
     */
    fun startCapture(seconds: Int): Int {
        if (!connected()) return -1
        if (!motionSupported()) return -2
        val secs = seconds.coerceIn(1, MAX_CAPTURE_SECONDS)
        captureRequested = true
        captureUntil = SystemClock.elapsedRealtime() + secs * 1000L
        service?.scheduleCaptureExpiry()
        if (!applyCaptureMode(true)) return -3
        OhlLog.i("touch", "capture on for ${secs}s")
        return 0
    }

    fun stopCapture() {
        captureRequested = false
        captureUntil = 0L
        applyCaptureMode(false)
        OhlLog.i("touch", "capture off")
    }

    /** Push the current capture state into the live AccessibilityServiceInfo. */
    fun applyCaptureMode(enabled: Boolean): Boolean {
        val s = service ?: return false
        if (Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            val info = s.serviceInfo ?: AccessibilityServiceInfo()
            var flags = info.flags
            flags = if (enabled) flags or AccessibilityServiceInfo.FLAG_SEND_MOTION_EVENTS
                    else flags and AccessibilityServiceInfo.FLAG_SEND_MOTION_EVENTS.inv()
            info.flags = flags
            var sources = 0
            if (enabled) {
                sources = InputDevice.SOURCE_TOUCHSCREEN
                if (InputDevice.SOURCE_STYLUS != 0) sources = sources or InputDevice.SOURCE_STYLUS
            }
            info.setMotionEventSources(sources)
            s.serviceInfo = info
            true
        }.getOrElse {
            lastError = it.message ?: "cannot apply capture mode"
            OhlLog.i("touch", "apply capture failed: ${it.message}")
            false
        }
    }

    /** Called from the service when a capture window runs out. */
    fun expireCaptureIfDue() {
        if (!captureRequested) return
        if (SystemClock.elapsedRealtime() < captureUntil) return
        captureRequested = false
        captureUntil = 0L
        applyCaptureMode(false)
        OhlLog.i("touch", "capture expired")
    }

    fun launchAccessibilitySettings(ctx: Context) {
        val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }.onFailure { lastError = it.message }
    }

    /* ---------------- event intake ---------------- */

    fun onMotion(event: MotionEvent) {
        runCatching {
            val count = event.pointerCount
            val idx = event.actionIndex.coerceIn(0, maxOf(0, count - 1))
            val pointers = JSONArray()
            for (i in 0 until count) {
                pointers.put(JSONObject()
                    .put("id", event.getPointerId(i))
                    .put("x", event.getX(i).toDouble())
                    .put("y", event.getY(i).toDouble())
                    .put("pr", event.getPressure(i).toDouble())
                    .put("sz", event.getSize(i).toDouble())
                    .put("tool", toolName(event.getToolType(i))))
            }
            val o = JSONObject()
                .put("seq", 0L)
                .put("t", event.eventTime * 1_000_000L)
                .put("a", actionName(event.actionMasked))
                .put("p", count)
                .put("x", event.getX(idx).toDouble())
                .put("y", event.getY(idx).toDouble())
                .put("pr", event.getPressure(idx).toDouble())
                .put("sz", event.getSize(idx).toDouble())
                .put("src", sourceName(event.source))
                .put("dev", event.deviceId)
                .put("pt", pointers)
            push(o, event)
        }.onFailure { lastError = it.message }
    }

    private fun push(o: JSONObject, event: MotionEvent) {
        val action = event.actionMasked
        lock.lock()
        try {
            seq += 1
            totalEvents += 1
            o.put("seq", seq)
            when (action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> downs += 1
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> ups += 1
                MotionEvent.ACTION_CANCEL -> cancels += 1
            }
            if (event.pointerCount > maxPointers) maxPointers = event.pointerCount
            events.addLast(o)
            while (events.size > MAX_EVENTS) events.removeFirst()
            more.signalAll()
        } finally {
            lock.unlock()
        }
    }

    fun onKey(event: KeyEvent): Boolean {
        runCatching {
            val o = JSONObject()
                .put("seq", 0L)
                .put("t", event.eventTime * 1_000_000L)
                .put("a", if (event.action == KeyEvent.ACTION_DOWN) "down" else "up")
                .put("code", event.keyCode)
                .put("name", keyName(event.keyCode))
                .put("repeat", event.repeatCount)
                .put("dev", event.deviceId)
            lock.lock()
            try {
                keySeq += 1
                totalKeys += 1
                o.put("seq", keySeq)
                keys.addLast(o)
                while (keys.size > MAX_KEYS) keys.removeFirst()
            } finally {
                lock.unlock()
            }
        }.onFailure { lastError = it.message }
        return false // never swallow: apps keep their buttons
    }

    /* ---------------- reads ---------------- */

    fun lastSeq(): Long = lock.withLock { seq }

    fun recentEvents(n: Int): List<JSONObject> = lock.withLock {
        events.toList().takeLast(n.coerceIn(0, MAX_EVENTS))
    }

    fun recentKeys(n: Int): List<JSONObject> = lock.withLock {
        keys.toList().takeLast(n.coerceIn(0, MAX_KEYS))
    }

    /** Wait until a new motion event lands after [afterSeq], or the timeout passes. */
    fun awaitEvent(afterSeq: Long, timeoutMs: Long): Boolean {
        if (lastSeq() > afterSeq) return true
        if (timeoutMs <= 0) return false
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        lock.lock()
        try {
            while (seq <= afterSeq) {
                val wait = deadline - SystemClock.elapsedRealtime()
                if (wait <= 0) return false
                runCatching { more.awaitNanos(wait * 1_000_000L) }
            }
            return true
        } finally {
            lock.unlock()
        }
    }

    fun clear() {
        lock.lock()
        try {
            events.clear()
            keys.clear()
            downs = 0; ups = 0; cancels = 0; maxPointers = 0
            more.signalAll()
        } finally {
            lock.unlock()
        }
    }

    fun snapshot(): FloatArray {
        if (!connected()) return floatArrayOf(0f, 0f, 0f, 0f)
        lock.withLock {
            val last = events.lastOrNull()
            return floatArrayOf(
                if (captureActive()) 1f else 0f,
                totalEvents.toFloat(),
                (last?.optDouble("x", 0.0) ?: 0.0).toFloat(),
                (last?.optDouble("y", 0.0) ?: 0.0).toFloat(),
                (last?.optDouble("pr", 0.0) ?: 0.0).toFloat(),
                totalKeys.toFloat(),
                captureLeftMs().toFloat(),
            )
        }
    }

    fun infoJson(ctx: Context?): JSONObject {
        val o = JSONObject()
            .put("key", "touch")
            .put("accessibilityEnabled", ctx?.let { accessibilityEnabled(it) } ?: false)
            .put("connected", connected())
            .put("motionSupported", motionSupported())
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("capturing", captureActive())
            .put("captureLeftMs", captureLeftMs())
            .put("maxPointers", maxPointers)
        lock.lock()
        try {
            o.put("events", totalEvents)
            o.put("keys", totalKeys)
            o.put("downs", downs)
            o.put("ups", ups)
            o.put("cancels", cancels)
            o.put("buffered", events.size)
        } finally {
            lock.unlock()
        }
        recentEvents(1).lastOrNull()?.let { o.put("last", it) }
        recentKeys(1).lastOrNull()?.let { o.put("lastKey", it) }
        o.put("error", lastError ?: JSONObject.NULL)
        return o
    }

    /* ---------------- naming ---------------- */

    fun actionName(action: Int): String = when (action) {
        MotionEvent.ACTION_DOWN -> "DOWN"
        MotionEvent.ACTION_UP -> "UP"
        MotionEvent.ACTION_MOVE -> "MOVE"
        MotionEvent.ACTION_CANCEL -> "CANCEL"
        MotionEvent.ACTION_OUTSIDE -> "OUTSIDE"
        MotionEvent.ACTION_POINTER_DOWN -> "POINTER_DOWN"
        MotionEvent.ACTION_POINTER_UP -> "POINTER_UP"
        MotionEvent.ACTION_HOVER_MOVE -> "HOVER_MOVE"
        MotionEvent.ACTION_HOVER_ENTER -> "HOVER_ENTER"
        MotionEvent.ACTION_HOVER_EXIT -> "HOVER_EXIT"
        else -> "action_$action"
    }

    private fun sourceName(source: Int): String = when (source and InputDevice.SOURCE_CLASS_MASK) {
        InputDevice.SOURCE_CLASS_POINTER -> when {
            (source and InputDevice.SOURCE_STYLUS) == InputDevice.SOURCE_STYLUS -> "stylus"
            (source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE -> "mouse"
            (source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD -> "touchpad"
            else -> "touchscreen"
        }
        InputDevice.SOURCE_CLASS_JOYSTICK -> "joystick"
        else -> "source_${Integer.toHexString(source)}"
    }

    private fun toolName(tool: Int): String = when (tool) {
        MotionEvent.TOOL_TYPE_FINGER -> "finger"
        MotionEvent.TOOL_TYPE_STYLUS -> "stylus"
        MotionEvent.TOOL_TYPE_MOUSE -> "mouse"
        MotionEvent.TOOL_TYPE_ERASER -> "eraser"
        else -> "unknown"
    }

    /** Stable Android name for any key code, e.g. VOLUME_UP or KEYCODE_123. */
    private fun keyName(code: Int): String =
        runCatching { KeyEvent.keyCodeToString(code) }.getOrDefault("KEYCODE_$code")
            .removePrefix("KEYCODE_")
}
