package com.openhwlab.modules

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.OhlLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * 0x17 Display matrix - what the panel can actually do.
 *
 * Ops (text):
 *   info        - resolution, density, refresh, rotation, state, modes, HDR
 *   modes       - every Display.Mode with its alternative refresh rates
 *   hdr         - supported HDR types + luminance bounds
 *   brightness  - current brightness setting (read-only)
 *
 * Read-only by design: changing modes needs an activity window, so the daemon only
 * reports the matrix and lets experiments reason about it.
 */
class DisplayMatrixModule : HardwareModule {
    override val id: Byte = 0x17
    override val key: String = "display_matrix"
    override val displayName: String = "Display matrix"
    override val category: String = "Sensor"
    override val description: String =
        "Panel capabilities: resolution, density, refresh rate, supported display modes, HDR " +
            "types and current brightness."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    override fun isSupported(context: Context): Boolean =
        context.getSystemService(Context.DISPLAY_SERVICE) is DisplayManager

    override fun start(context: Context): Boolean = true

    override fun stop() {}

    override fun snapshot(): FloatArray {
        val d = display() ?: return FloatArray(0)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        d.getRealMetrics(m)
        return floatArrayOf(
            d.refreshRate,
            m.widthPixels.toFloat(),
            m.heightPixels.toFloat(),
            m.densityDpi.toFloat(),
        )
    }

    override fun execute(payload: ByteArray): ByteArray {
        val cmd = String(payload, Charsets.UTF_8).trim()
        val json = when {
            cmd.isEmpty() || cmd == "info" -> infoJson()
            cmd == "modes" -> JSONObject().put("key", key).put("modes", modesJson(display()))
            cmd == "hdr" -> JSONObject().put("key", key).put("hdr", hdrJson(display()))
            cmd == "brightness" -> brightnessJson()
            else -> JSONObject().put("error", "unknown command")
                .put("cmds", JSONArray().put("info").put("modes").put("hdr").put("brightness"))
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    override fun statusJson(): String = infoJson().toString()

    private fun display(): Display? {
        val ctx = AppCtx.get() ?: return null
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        return dm.getDisplay(Display.DEFAULT_DISPLAY)
    }

    private fun infoJson(): JSONObject {
        val ctx = AppCtx.get()
        val d = display()
            ?: return JSONObject().put("key", key).put("error", "no display")
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        d.getRealMetrics(metrics)
        val o = JSONObject()
            .put("key", key)
            .put("name", d.name)
            .put("displayId", d.displayId)
            .put("widthPx", metrics.widthPixels)
            .put("heightPx", metrics.heightPixels)
            .put("densityDpi", metrics.densityDpi)
            .put("density", metrics.density.toDouble())
            .put("xdpi", metrics.xdpi.toDouble())
            .put("ydpi", metrics.ydpi.toDouble())
            .put("refreshHz", d.refreshRate.toDouble())
            .put("rotation", d.rotation)
            .put("state", d.state)
        if (Build.VERSION.SDK_INT >= 23) {
            val mode = d.mode
            o.put("modeId", mode.modeId)
            o.put("modeWidth", mode.physicalWidth)
            o.put("modeHeight", mode.physicalHeight)
            o.put("modeRefreshHz", mode.refreshRate.toDouble())
            o.put("modes", modesJson(d))
        }
        if (Build.VERSION.SDK_INT >= 24) {
            o.put("isHdr", runCatching { d.isHdr }.getOrDefault(false))
            o.put("hdr", hdrJson(d))
        }
        if (Build.VERSION.SDK_INT >= 26) {
            o.put("wideColorGamut", runCatching { d.isWideColorGamut }.getOrDefault(false))
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val rates = JSONArray()
            runCatching { d.supportedRefreshRates }
                .getOrDefault(FloatArray(0))
                .forEach { rates.put(it.toDouble()) }
            o.put("supportedRefreshRates", rates)
        }
        val ratesFromModes = JSONArray()
        if (Build.VERSION.SDK_INT >= 23) {
            val seen = linkedSetOf<Float>()
            runCatching { d.supportedModes }.getOrDefault(emptyArray<Display.Mode>()).forEach { seen.add(it.refreshRate) }
            seen.sorted().forEach { ratesFromModes.put(it.toDouble()) }
        }
        o.put("refreshRatesFromModes", ratesFromModes)
        brightnessInto(o)
        ctx?.let { o.put("package", it.packageName) }
        return o
    }

    private fun modesJson(d: Display?): JSONArray {
        val arr = JSONArray()
        if (d == null || Build.VERSION.SDK_INT < 23) return arr
        runCatching { d.supportedModes }.getOrDefault(emptyArray<Display.Mode>()).forEach { mode ->
            val alt = JSONArray()
            runCatching { mode.alternativeRefreshRates }
                .getOrDefault(FloatArray(0))
                .forEach { alt.put(it.toDouble()) }
            arr.put(JSONObject()
                .put("modeId", mode.modeId)
                .put("width", mode.physicalWidth)
                .put("height", mode.physicalHeight)
                .put("refreshHz", mode.refreshRate.toDouble())
                .put("alternativeRefreshRates", alt))
        }
        return arr
    }

    private fun hdrJson(d: Display?): JSONObject {
        val o = JSONObject()
        if (d == null || Build.VERSION.SDK_INT < 24) {
            return o.put("supported", JSONArray())
        }
        val caps = runCatching { d.hdrCapabilities }.getOrNull()
        val types = JSONArray()
        caps?.supportedHdrTypes?.forEach { types.put(hdrName(it)) }
        o.put("supportedTypes", types)
        o.put("maxLuminance", caps?.desiredMaxLuminance?.toDouble() ?: 0.0)
        o.put("maxAverageLuminance", caps?.desiredMaxAverageLuminance?.toDouble() ?: 0.0)
        o.put("minLuminance", caps?.desiredMinLuminance?.toDouble() ?: 0.0)
        return o
    }

    private fun brightnessJson(): JSONObject {
        val o = JSONObject().put("key", key)
        brightnessInto(o)
        return o
    }

    private fun brightnessInto(o: JSONObject) {
        val ctx = AppCtx.get() ?: return
        val cr = ctx.contentResolver
        val level = runCatching {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)
        val mode = runCatching {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrDefault(-1)
        o.put("brightness", level)
        o.put("brightnessMode", mode)
        o.put("brightnessFraction", if (level >= 0) level / 255.0 else null)
    }

    private fun hdrName(type: Int): String = when (type) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "dolby_vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "hdr10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "hlg"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "hdr10_plus"
        else -> "type_$type"
    }
}
