package com.openhwlab.modules

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.os.BatteryManager
import android.os.Build
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PowerTelemetryModule : HardwareModule {
    override val id: Byte = 0x0D
    override val key: String = "power_telemetry"
    override val displayName: String = "Power / thermal telemetry"
    override val category: String = "System"
    override val description: String = "Battery voltage/current/temp/charge, thermal status. Zero sensors, safe on 1GB."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 1
    override var lastError: String? = null

    private val last = AtomicReference(FloatArray(7))
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ohl-power").apply { isDaemon = true } }
    @Volatile private var task: ScheduledFuture<*>? = null

    override fun isSupported(context: Context): Boolean = true

    override fun start(context: Context): Boolean {
        stop()
        val periodMs = (1000L / sampleRateHz.coerceIn(1, 10))
        task = exec.scheduleAtFixedRate({ runCatching { sample(context) } }, 0, periodMs, TimeUnit.MILLISECONDS)
        return true
    }

    override fun stop() {
        task?.cancel(false)
        task = null
    }

    private fun sample(context: Context) {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) level * 100f / scale else -1f
        val voltageMv = (intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1).toFloat()
        val tempTenthsC = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -9999) ?: -9999).toFloat()
        val plugged = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0).toFloat()
        val status = (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1).toFloat()
        val nowUa = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toFloat()
        } else -1f
        val chargeUah = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).toFloat()
        } else -1f
        // [pct, voltage_mV, temp_C, plugged, status, current_uA, charge_uAh]
        last.set(floatArrayOf(pct, voltageMv, tempTenthsC / 10f, plugged, status, nowUa, chargeUah))
    }

    override fun snapshot(): FloatArray = last.get()

    override fun statusJson(): String {
        val v = snapshot()
        return "{\"key\":\"$key\",\"pct\":${v[0]},\"voltageMv\":${v[1]},\"tempC\":${v[2]},\"plugged\":${v[3]},\"status\":${v[4]},\"currentUa\":${v[5]},\"chargeUah\":${v[6]}}"
    }
}

class TorchModule : HardwareModule {
    override val id: Byte = 0x0B
    override val key: String = "display_torch"
    override val displayName: String = "Torch / flashlight"
    override val category: String = "Actuator"
    override val description: String = "Camera torch on/off. Actuator: disabled by default."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    @Volatile private var torchOn: Boolean = false
    @Volatile private var camId: String? = null

    override fun isSupported(context: Context): Boolean {
        return context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_FLASH)
    }

    override fun start(context: Context): Boolean {
        camId = findTorchCamera(context)
        if (camId == null) { lastError = "no torch camera"; return false }
        return true
    }

    override fun stop() {
        val ctx = AppCtx.get()
        if (ctx != null && torchOn) runCatching { setTorch(ctx, false) }
        torchOn = false
    }

    override fun snapshot(): FloatArray = floatArrayOf(if (torchOn) 1f else 0f)

    override fun execute(payload: ByteArray): ByteArray {
        val ctx = AppCtx.get() ?: return "no-context".toByteArray()
        // Accept both the binary byte ABI (0=off, 1=on, 2=toggle) and the text shell ABI.
        val text = String(payload, Charsets.UTF_8).trim().lowercase()
        val wantOn = when (text) {
            "on", "1", "true", "enable" -> true
            "off", "0", "false", "disable" -> false
            "toggle", "" -> !torchOn
            else -> if (payload.size == 1) when (payload[0].toInt()) {
                0 -> false
                1 -> true
                else -> !torchOn
            } else !torchOn
        }
        setTorch(ctx, wantOn)
        val o = org.json.JSONObject().put("key", key).put("on", torchOn)
        if (!torchOn) lastError?.let { o.put("error", it) }
        return o.toString().toByteArray()
    }

    private fun setTorch(context: Context, on: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            lastError = "torch control needs Android 6+"
            return
        }
        val id = camId ?: findTorchCamera(context) ?: run { lastError = "no torch"; return }
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cm.setTorchMode(id, on)
        torchOn = on
    }

    private fun findTorchCamera(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (id in cm.cameraIdList) {
            val hasFlash = cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (hasFlash) return id
        }
        return null
    }

    override fun statusJson(): String = "{\"key\":\"$key\",\"torchOn\":$torchOn}"
}

object SystemModuleRegistrar {
    fun registerAll() {
        ModuleRegistry.registerIfAbsent(PowerTelemetryModule())
        ModuleRegistry.registerIfAbsent(TorchModule())
        ModuleRegistry.registerIfAbsent(DoctorModule())
    }
}
