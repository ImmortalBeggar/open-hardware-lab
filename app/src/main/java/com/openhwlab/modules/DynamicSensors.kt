package com.openhwlab.modules

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Generic sensor module for ANY sensor reported by Android.
 * This is what makes the service "full hardware/sensors access" without rebuilding:
 * every sensor present on the device is registered at service startup.
 */
class DynamicSensorModule(
    override val id: Byte,
    override val key: String,
    override val displayName: String,
    private val sensorType: Int,
    private val sensorName: String,
    private val vendor: String,
) : HardwareModule, SensorEventListener {

    override val category: String = "Sensor"
    override val description: String = "$sensorName ($vendor, type=$sensorType)"
    override val requiresPermission: String? = when (sensorType) {
        Sensor.TYPE_HEART_RATE, Sensor.TYPE_HEART_BEAT -> "android.permission.BODY_SENSORS"
        Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR -> if (Build.VERSION.SDK_INT >= 29) "android.permission.ACTIVITY_RECOGNITION" else null
        else -> null
    }
    override val minTier: ElasticHardwareProbe.DeviceTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    /** 0 = max (SENSOR_DELAY_FASTEST), otherwise explicit Hz in 1..1000. */
    override var sampleRateHz: Int = 50
    override var lastError: String? = null

    private var sm: SensorManager? = null
    private var sensor: Sensor? = null
    private val last = AtomicReference(FloatArray(0))
    @Volatile private var firstSample = CountDownLatch(1)
    @Volatile private var lastTsNs: Long = 0L
    @Volatile private var accuracy: Int = 0

    override fun isSupported(context: Context): Boolean {
        val mgr = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        return mgr.getSensorList(sensorType).any { it.name == sensorName }
    }

    override fun start(context: Context): Boolean {
        val mgr = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val s = mgr.getSensorList(sensorType).firstOrNull { it.name == sensorName }
            ?: mgr.getDefaultSensor(sensorType)
            ?: run { lastError = "sensor not present"; return false }
        sensor = s
        sm = mgr
        last.set(FloatArray(0))
        firstSample = CountDownLatch(1)
        val ok = mgr.registerListener(this, s, delayUsFor(s))
        if (!ok) lastError = "registerListener failed"
        return ok
    }

    /** Requested period in microseconds. 0 means SENSOR_DELAY_FASTEST (driver max). */
    private fun delayUsFor(s: Sensor): Int {
        if (sampleRateHz <= 0) return 0 // SENSOR_DELAY_FASTEST — as fast as the driver allows
        val desiredUs = 1_000_000 / sampleRateHz.coerceIn(1, 1000)
        val minUs = if (s.minDelay > 0) s.minDelay else 0
        return maxOf(desiredUs, minUs)
    }

    /** Highest rate the HAL will actually accept, in Hz (0 = unknown). */
    override fun maxRateHz(): Int {
        val x = sensor ?: return 0
        return if (x.minDelay > 0) 1_000_000 / x.minDelay else 0
    }

    override fun execute(payload: ByteArray): ByteArray {
        val parts = String(payload, Charsets.UTF_8).trim().split(Regex("\\s+"))
        return when (parts[0]) {
            "", "info", "status" -> statusJson().toByteArray()
            "rate" -> {
                val arg = parts.getOrNull(1)
                    ?: return """{"error":"usage: rate <hz|max> (0/max = fastest)"}""".toByteArray()
                val hz = if (arg.equals("max", true) || arg == "fastest") 0 else arg.toIntOrNull()
                    ?: return """{"error":"usage: rate <hz|max> (0/max = fastest)"}""".toByteArray()
                if (hz < 0 || hz > 1000) {
                    return """{"error":"rate out of range 0..1000 Hz"}""".toByteArray()
                }
                sampleRateHz = hz
                val ctx = AppCtx.get()
                val s = sensor
                val mgr = sm
                if (isEnabled && ctx != null && s != null && mgr != null) {
                    synchronized(this) {
                        runCatching { mgr.unregisterListener(this) }
                        runCatching { mgr.registerListener(this, s, delayUsFor(s)) }
                    }
                }
                """{"key":"$key","rateHz":$sampleRateHz,"maxHz":${maxRateHz()},"enabled":$isEnabled}""".toByteArray()
            }
            else -> """{"error":"unknown command","cmds":["info","rate <hz|max>"]}""".toByteArray()
        }
    }

    override fun stop() {
        runCatching { sm?.unregisterListener(this) }
        sm = null
        sensor = null
    }

    override fun snapshot(): FloatArray = last.get()

    /**
     * Socket callers may ask for a short wait right after `enable`; the UI never calls this.
     * Once a sample has arrived the latch is open forever, so this is free afterwards.
     */
    override fun snapshotBlocking(maxWaitMs: Long): FloatArray {
        if (isEnabled && last.get().isEmpty()) {
            runCatching { firstSample.await(maxWaitMs.coerceIn(0L, 2000L), TimeUnit.MILLISECONDS) }
        }
        return last.get()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val src = event.values
        val copy = FloatArray(src.size)
        System.arraycopy(src, 0, copy, 0, src.size)
        last.set(copy)
        lastTsNs = event.timestamp
        firstSample.countDown()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) { this.accuracy = accuracy }

    override fun statusJson(): String {
        val v = last.get()
        val s = sensor
        val sb = StringBuilder(96)
        sb.append("{\"key\":\"").append(key).append("\",\"type\":").append(sensorType)
        sb.append(",\"name\":\"").append(esc(sensorName)).append("\"")
        sb.append(",\"enabled\":").append(isEnabled)
        sb.append(",\"rateHz\":").append(sampleRateHz)
        sb.append(",\"maxHz\":").append(maxRateHz())
        sb.append(",\"minDelayUs\":").append(s?.minDelay ?: 0)
        sb.append(",\"maxDelayUs\":").append(s?.maxDelay ?: 0)
        sb.append(",\"accuracy\":").append(accuracy)
        sb.append(",\"tsNs\":").append(lastTsNs).append(",\"values\":[")
        for (i in v.indices) { if (i > 0) sb.append(','); sb.append(v[i]) }
        sb.append("]}")
        return sb.toString()
    }

    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
}

object DynamicSensorRegistrar {
    /**
     * Registers one module per physical sensor. IDs start at 0x20.
     * Safe to call multiple times (skips already-registered IDs/keys).
     */
    fun registerAll(context: Context) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensors = sm.getSensorList(Sensor.TYPE_ALL)
        var nextId = 0x20
        for (s in sensors) {
            val id = nextId.toByte()
            nextId++
            if (nextId > 0x7E) break // reserve 0x7F for panic; keep within signed byte range cleanly
            val safeName = s.name.lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(40)
            val key = "sensor_t${s.type}_${safeName}_${id.toInt() and 0xFF}"
            if (ModuleRegistry.getByKey(key) != null) continue
            val display = "${friendlyTypeName(s.type)}: ${s.name}"
            ModuleRegistry.register(DynamicSensorModule(id, key, display, s.type, s.name, s.vendor))
        }
    }

    fun friendlyTypeName(type: Int): String = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "Accelerometer"
        35 -> "Accelerometer (uncal)" // TYPE_ACCELEROMETER_UNCALIBRATED
        Sensor.TYPE_MAGNETIC_FIELD -> "Magnetometer"
        14 -> "Magnetometer (uncal)" // TYPE_MAGNETIC_FIELD_UNCALIBRATED
        Sensor.TYPE_GYROSCOPE -> "Gyroscope"
        16 -> "Gyroscope (uncal)" // TYPE_GYROSCOPE_UNCALIBRATED
        Sensor.TYPE_LIGHT -> "Light"
        Sensor.TYPE_PRESSURE -> "Barometer"
        Sensor.TYPE_PROXIMITY -> "Proximity"
        Sensor.TYPE_GRAVITY -> "Gravity"
        Sensor.TYPE_LINEAR_ACCELERATION -> "Linear accel"
        Sensor.TYPE_ROTATION_VECTOR -> "Rotation vector"
        Sensor.TYPE_ORIENTATION -> "Orientation"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "Humidity"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "Ambient temp"
        Sensor.TYPE_TEMPERATURE -> "Temperature"
        Sensor.TYPE_STEP_COUNTER -> "Step counter"
        Sensor.TYPE_STEP_DETECTOR -> "Step detector"
        Sensor.TYPE_HEART_RATE -> "Heart rate"
        Sensor.TYPE_HEART_BEAT -> "Heart beat"
        Sensor.TYPE_SIGNIFICANT_MOTION -> "Significant motion"
        17 -> "Significant motion"
        18 -> "Step detector"
        19 -> "Step counter"
        20 -> "Geomagnetic rotation"
        21 -> "Heart rate"
        15 -> "Game rotation vector"
        11 -> "Rotation vector"
        9 -> "Gravity"
        10 -> "Linear acceleration"
        4 -> "Gyroscope"
        2 -> "Magnetometer"
        1 -> "Accelerometer"
        5 -> "Light"
        6 -> "Pressure"
        8 -> "Proximity"
        22 -> "Tilt detector"
        23 -> "Wake gesture"
        24 -> "Glance gesture"
        25 -> "Pickup gesture"
        26 -> "Wrist tilt"
        29 -> "Stationary detect"
        30 -> "Motion detect"
        34 -> "Low latency off-body detect"
        36 -> "Hinge angle"
        else -> "Sensor type $type"
    }
}
