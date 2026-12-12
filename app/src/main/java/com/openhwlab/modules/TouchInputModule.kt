package com.openhwlab.modules

import android.content.Context
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.TouchBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * 0x18 Touch & buttons - digitizer samples and hardware keys without root.
 *
 * Ops (text):
 *   info                       - service state, capture state, counters
 *   setup                      - what the user must tap to enable observation
 *   on [seconds]               - start raw digitizer capture (default 15 s, max 900 s)
 *   off                        - stop capture immediately
 *   events [n]                 - most recent motion events as JSON
 *   wait [ms] [afterSeq]       - long-poll: one event once seq > afterSeq
 *   keys [n]                   - most recent key events
 *   clear                      - empty the ring buffers
 *
 * Buttons work as soon as the service is on. Motion capture is opt-in because Android
 * stops delivering touches to apps while a service holds the touchscreen source.
 */
class TouchInputModule : HardwareModule {
    override val id: Byte = 0x18
    override val key: String = "touch"
    override val displayName: String = "Touch & buttons"
    override val category: String = "Sensor"
    override val description: String =
        "Global digitizer samples (multi-touch positions, pressure, size, tool) and hardware " +
            "key events via the accessibility pipeline. Buttons are observe-only; touch capture " +
            "is opt-in and time limited."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    override fun isSupported(context: Context): Boolean = true

    override fun start(context: Context): Boolean {
        if (!TouchBridge.accessibilityEnabled(context)) {
            // Enabled anyway: the module is useful the moment the user flips the service on.
            lastError = "accessibility service not enabled yet"
        } else {
            lastError = null
        }
        return true
    }

    override fun stop() {
        TouchBridge.stopCapture()
    }

    override fun snapshot(): FloatArray = TouchBridge.snapshot()

    override fun execute(payload: ByteArray): ByteArray {
        val cmd = String(payload, Charsets.UTF_8).trim()
        val parts = cmd.split(Regex("\\s+"))
        val head = parts.firstOrNull().orEmpty().lowercase()
        val json = when (head) {
            "", "info", "status" -> TouchBridge.infoJson(AppCtx.get())
            "setup" -> setupJson()
            "on", "start", "capture" -> captureJson(parts.getOrNull(1)?.toIntOrNull() ?: 15)
            "off", "stop" -> {
                TouchBridge.stopCapture()
                JSONObject().put("key", key).put("capturing", false).put("ok", true)
            }
            "events" -> eventsJson(parts.getOrNull(1)?.toIntOrNull() ?: 50)
            "wait" -> waitJson(
                parts.getOrNull(1)?.toLongOrNull() ?: 5000L,
                parts.getOrNull(2)?.toLongOrNull() ?: TouchBridge.lastSeq(),
            )
            "keys" -> keysJson(parts.getOrNull(1)?.toIntOrNull() ?: 50)
            "clear" -> {
                TouchBridge.clear()
                JSONObject().put("key", key).put("cleared", true)
            }
            "settings" -> {
                AppCtx.get()?.let { TouchBridge.launchAccessibilitySettings(it) }
                JSONObject().put("key", key).put("opened", true)
            }
            else -> JSONObject().put("error", "unknown command")
                .put("cmds", JSONArray().put("info").put("setup").put("on [seconds]").put("off")
                    .put("events [n]").put("wait [ms] [seq]").put("keys [n]").put("clear"))
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    override fun statusJson(): String = TouchBridge.infoJson(AppCtx.get()).toString()

    private fun setupJson(): JSONObject {
        val ctx = AppCtx.get()
        val o = JSONObject().put("key", key)
        o.put("steps", JSONArray()
            .put("Open Settings > Accessibility > Installed services > Open Hardware Lab")
            .put("Turn on \"Touch & buttons\", then return to the app")
            .put("Buttons stream immediately; run `ohl touch on 30` to sample touch positions")
            .put("Raw capture stops delivering touches to apps while active, so it auto-expires"))
        o.put("settingsAction", android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
        o.put("enabled", ctx?.let { TouchBridge.accessibilityEnabled(it) } ?: false)
        o.put("connected", TouchBridge.connected())
        return o
    }

    private fun captureJson(seconds: Int): JSONObject {
        val o = JSONObject().put("key", key)
        return when (val rc = TouchBridge.startCapture(seconds)) {
            0 -> {
                lastError = null
                o.put("ok", true)
                    .put("capturing", true)
                    .put("seconds", TouchBridge.captureLeftMs() / 1000.0)
                    .put("note", "touches are observed, not delivered, until this expires")
            }
            -1 -> o.put("error", "accessibility service not connected")
                .put("hint", "enable it in Settings > Accessibility > Open Hardware Lab")
            -2 -> o.put("error", "raw motion capture needs Android 12+")
                .put("sdkInt", android.os.Build.VERSION.SDK_INT)
            else -> o.put("error", "cannot apply capture mode (rc=$rc)")
                .put("detail", TouchBridge.error() ?: JSONObject.NULL)
        }
    }

    private fun eventsJson(n: Int): JSONObject {
        val arr = JSONArray()
        TouchBridge.recentEvents(n).forEach { arr.put(it) }
        return JSONObject().put("key", key)
            .put("count", arr.length())
            .put("total", TouchBridge.lastSeq())
            .put("capturing", TouchBridge.captureActive())
            .put("events", arr)
    }

    private fun waitJson(timeoutMs: Long, afterSeq: Long): JSONObject {
        val clamped = timeoutMs.coerceIn(0, 60_000)
        val got = TouchBridge.awaitEvent(afterSeq, clamped)
        val o = JSONObject().put("key", key).put("got", got).put("waitedMs", clamped)
        val last = TouchBridge.recentEvents(1).lastOrNull()
        if (got && last != null) o.put("event", last)
        o.put("lastSeq", TouchBridge.lastSeq())
        return o
    }

    private fun keysJson(n: Int): JSONObject {
        val arr = JSONArray()
        TouchBridge.recentKeys(n).forEach { arr.put(it) }
        return JSONObject().put("key", key)
            .put("count", arr.length())
            .put("keys", arr)
    }
}
