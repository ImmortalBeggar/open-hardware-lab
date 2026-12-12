package com.openhwlab.core

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

object ElasticHardwareProbe {

    enum class DeviceTier(val label: String, val maxConcurrentModules: Int, val maxSampleHz: Int, val mmapKb: Int) {
        TIER_MINUS_1_MICRO("Tier -1: Micro / 1GB (legacy)", 2, 5, 512),
        TIER_0_LEGACY("Tier 0: Legacy / Spare Node (2-3GB)", 3, 15, 1024),
        TIER_1_ENTRY("Tier 1: Entry / Mid-Range (4-6GB)", 6, 50, 2048),
        TIER_2_PERFORMANCE("Tier 2: Performance (8-12GB)", 12, 120, 8192),
        TIER_3_FLAGSHIP("Tier 3: Flagship / Workstation (16GB+)", 21, 200, 16384)
    }

    fun classifyTier(totalRamMb: Long, isLowRam: Boolean): DeviceTier = when {
        isLowRam || totalRamMb <= 1500L -> DeviceTier.TIER_MINUS_1_MICRO
        totalRamMb <= 3200L -> DeviceTier.TIER_0_LEGACY
        totalRamMb <= 6500L -> DeviceTier.TIER_1_ENTRY
        totalRamMb <= 13000L -> DeviceTier.TIER_2_PERFORMANCE
        else -> DeviceTier.TIER_3_FLAGSHIP
    }

    fun totalRamMb(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return memInfo.totalMem / (1024 * 1024)
    }

    fun availRamMb(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return memInfo.availMem / (1024 * 1024)
    }

    fun isLowRamDevice(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.isLowRamDevice
    }

    fun scan(context: Context): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val totalMb = memInfo.totalMem / (1024 * 1024)
        val availMb = memInfo.availMem / (1024 * 1024)
        val lowRam = am.isLowRamDevice
        val tier = classifyTier(totalMb, lowRam)
        val pm = context.packageManager
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

        val sensorArray = JSONArray()
        for (s in sm.getSensorList(Sensor.TYPE_ALL)) {
            val o = JSONObject()
            o.put("type", s.type)
            o.put("name", s.name)
            o.put("vendor", s.vendor)
            o.put("maxRange", s.maximumRange.toDouble())
            o.put("resolution", s.resolution.toDouble())
            o.put("minDelayUs", s.minDelay)
            o.put("powerMa", s.power.toDouble())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                o.put("maxDelayUs", s.maxDelay)
                o.put("isWakeUp", s.isWakeUpSensor)
            }
            sensorArray.put(o)
        }

        val caps = JSONObject()
        caps.put("lowRam", lowRam)
        caps.put("accelerometer", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER))
        caps.put("gyroscope", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE))
        caps.put("compass", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_COMPASS))
        caps.put("barometer", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_BAROMETER))
        caps.put("light", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_LIGHT))
        caps.put("proximity", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_PROXIMITY))
        caps.put("heartRate", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_HEART_RATE))
        caps.put("stepCounter", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_STEP_COUNTER))
        caps.put("camera", pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
        caps.put("flash", pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH))
        caps.put("nfc", pm.hasSystemFeature(PackageManager.FEATURE_NFC))
        caps.put("usbHost", pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST))
        caps.put("ble", pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
        caps.put("wifi", pm.hasSystemFeature(PackageManager.FEATURE_WIFI))
        caps.put("gps", pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS))
        caps.put("microphone", pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            caps.put("wifiRtt", pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT))
        }

        val root = JSONObject()
        root.put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
        root.put("sdkInt", Build.VERSION.SDK_INT)
        root.put("release", Build.VERSION.RELEASE)
        root.put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        root.put("totalRamMb", totalMb)
        root.put("availRamMb", availMb)
        root.put("lowRamDevice", lowRam)
        root.put("tier", tier.label)
        root.put("tierId", tier.name)
        root.put("maxConcurrentModules", tier.maxConcurrentModules)
        root.put("maxSampleHz", tier.maxSampleHz)
        root.put("mmapKb", tier.mmapKb)
        root.put("capabilities", caps)
        root.put("sensorCount", sensorArray.length())
        root.put("sensors", sensorArray)
        return root
    }
}
