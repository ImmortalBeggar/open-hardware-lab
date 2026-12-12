package com.openhwlab.modules

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.GpsStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.FileIo
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import com.openhwlab.core.OhlLog
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 0x0C GNSS / location - real fixes, not a stub.
 *
 * Ops: info | status | nmea [n] | nmeasave | nmeaclear
 *      raw [n] | rawsave | rawclear
 *
 * Raw NMEA sentences are ring-buffered; `nmeasave` writes them to the output dir so
 * they can be pulled back to a shell for offline RTK/post-processing work.
 *
 * API 24+ raw measurements expose the receiver clock (bias, drift) and per-satellite
 * pseudorange/Doppler/C-N0, which is what turns the phone into a timing/atomic-clock
 * experiment node.
 */
class GnssModule : HardwareModule {
    override val id: Byte = 0x0C
    override val key: String = "gnss_location"
    override val displayName: String = "GNSS / location"
    override val category: String = "Radio"
    override val description: String =
        "GPS/GNSS fixes: latitude, longitude, altitude, speed, bearing, accuracy and satellite count. " +
            "Requires fine location permission and outdoor sky view."
    override val requiresPermission: String? = Manifest.permission.ACCESS_FINE_LOCATION
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 1
    override var lastError: String? = null

    private val last = AtomicReference<Location?>(null)
    @Volatile private var sats: Int = -1
    @Volatile private var provider: String = "-"
    private var lm: LocationManager? = null
    private var gnssCb: GnssStatus.Callback? = null
    private var nmeaLegacy: GpsStatus.NmeaListener? = null
    private var nmeaModern: Any? = null
    private val nmeaLines = ArrayDeque<String>()
    private val nmeaLock = Any()

    // Raw GNSS measurements (API 24+). 16 recent epochs is enough for live inspection and
    // keeps memory tiny even on a 1 GB device.
    @Volatile private var rawSupported = false
    @Volatile private var rawEvents = 0L
    private var measCb: GnssMeasurementsEvent.Callback? = null
    private val rawEpochs = ArrayDeque<JSONObject>()
    private val rawLock = Any()

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) { last.set(location) }
        @Deprecated("deprecated in API 30")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    override fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)

    override fun start(context: Context): Boolean {
        if (!hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)) {
            lastError = "ACCESS_FINE_LOCATION not granted"
            return false
        }
        val mgr = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm = mgr
        val hasGps = runCatching { mgr.allProviders.contains(LocationManager.GPS_PROVIDER) }
            .getOrDefault(false)
        val p = if (hasGps) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
        provider = p
        val ok = runCatching {
            mgr.requestLocationUpdates(p, 1000L, 0f, listener, Looper.getMainLooper())
            true
        }.getOrElse { lastError = it.message; false }
        if (Build.VERSION.SDK_INT >= 24) {
            runCatching {
                val cb = object : GnssStatus.Callback() {
                    override fun onSatelliteStatusChanged(status: GnssStatus) {
                        sats = status.satelliteCount
                    }
                }
                gnssCb = cb
                mgr.registerGnssStatusCallback(cb)
            }
        }
        if (Build.VERSION.SDK_INT >= 24) {
            runCatching {
                val cb = object : GnssMeasurementsEvent.Callback() {
                    override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
                        rawEvents++
                        val o = epochJson(event)
                        synchronized(rawLock) {
                            rawEpochs.addLast(o)
                            while (rawEpochs.size > 16) rawEpochs.removeFirst()
                        }
                    }

                    override fun onStatusChanged(status: Int) {
                        rawSupported = status == GnssMeasurementsEvent.Callback.STATUS_READY
                    }
                }
                measCb = cb
                mgr.registerGnssMeasurementsCallback(cb)
                rawSupported = true
                OhlLog.i("gnss", "raw measurements callback registered")
            }.onFailure {
                rawSupported = false
                OhlLog.i("gnss", "raw measurements unavailable: ${it.message}")
            }
        }
        runCatching { startNmea(mgr) }
        OhlLog.i("gnss", "listening on $p")
        return ok
    }

    override fun stop() {
        runCatching { lm?.removeUpdates(listener) }
        if (Build.VERSION.SDK_INT >= 24) {
            runCatching { gnssCb?.let { lm?.unregisterGnssStatusCallback(it) } }
            runCatching { measCb?.let { lm?.unregisterGnssMeasurementsCallback(it) } }
            measCb = null
        }
        if (Build.VERSION.SDK_INT >= 24) {
            runCatching {
                (nmeaModern as? OnNmeaMessageListener)?.let { lm?.removeNmeaListener(it) }
            }
        }
        runCatching {
            @Suppress("DEPRECATION")
            nmeaLegacy?.let { lm?.removeNmeaListener(it) }
        }
        lm = null
        gnssCb = null
        nmeaModern = null
        nmeaLegacy = null
    }

    private fun startNmea(mgr: LocationManager) {
        if (Build.VERSION.SDK_INT >= 24) {
            val l = OnNmeaMessageListener { line, _ -> addNmea(line) }
            nmeaModern = l
            mgr.addNmeaListener(l)
        } else {
            @Suppress("DEPRECATION")
            val l = GpsStatus.NmeaListener { _, line -> addNmea(line) }
            nmeaLegacy = l
            @Suppress("DEPRECATION")
            mgr.addNmeaListener(l)
        }
    }

    private fun addNmea(line: String?) {
        val clean = line?.trim()?.trimEnd() ?: return
        if (clean.isEmpty() || !clean.startsWith("$")) return
        synchronized(nmeaLock) {
            nmeaLines.addLast(clean)
            while (nmeaLines.size > 512) nmeaLines.removeFirst()
        }
    }

    private fun nmeaSnapshot(n: Int): List<String> = synchronized(nmeaLock) {
        nmeaLines.toList().takeLast(n)
    }

    /** One raw epoch: receiver clock + every satellite measurement. */
    private fun epochJson(e: GnssMeasurementsEvent): JSONObject {
        val clk = e.clock
        val c = JSONObject()
            .put("timeNanos", clk.timeNanos)
            .put("fullBiasNanos", clk.fullBiasNanos)
            .put("biasNanos", clk.biasNanos)
            .put("biasUncertaintyNanos", clk.biasUncertaintyNanos)
            .put("driftNanosPerSecond", clk.driftNanosPerSecond)
            .put("driftUncertaintyNanosPerSecond", clk.driftUncertaintyNanosPerSecond)
            .put("hwClockDiscontinuityCount", clk.hardwareClockDiscontinuityCount)
        if (Build.VERSION.SDK_INT >= 29) c.put("elapsedRealtimeNanos", clk.elapsedRealtimeNanos)
        val arr = JSONArray()
        for (m in e.measurements) {
            val o = JSONObject()
                .put("svid", m.svid)
                .put("constellation", m.constellationType)
                .put("state", m.state)
                .put("receivedSvTimeNanos", m.receivedSvTimeNanos)
                .put("receivedSvTimeUncertaintyNanos", m.receivedSvTimeUncertaintyNanos)
                .put("pseudorangeRateMps", m.pseudorangeRateMetersPerSecond)
                .put("pseudorangeRateUncertaintyMps", m.pseudorangeRateUncertaintyMetersPerSecond)
                .put("cn0DbHz", m.cn0DbHz.toDouble())
                .put("multipath", m.multipathIndicator)
            if (Build.VERSION.SDK_INT >= 26 && m.hasCarrierFrequencyHz()) {
                o.put("carrierFrequencyHz", m.carrierFrequencyHz)
            }
            if (Build.VERSION.SDK_INT >= 29) {
                o.put("snrInDb", m.snrInDb.toDouble())
            }
            if (Build.VERSION.SDK_INT >= 30) {
                o.put("basebandCn0DbHz", m.basebandCn0DbHz.toDouble())
            }
            arr.put(o)
        }
        return JSONObject().put("tsNs", ModuleRegistry.monotonicNanos()).put("clock", c)
            .put("satellites", arr)
    }

    private fun rawSnapshot(n: Int): List<JSONObject> = synchronized(rawLock) {
        rawEpochs.toList().takeLast(n)
    }

    override fun snapshot(): FloatArray {
        val l = last.get() ?: return FloatArray(0)
        val age = (System.currentTimeMillis() - l.time) / 1000.0
        return floatArrayOf(
            l.latitude.toFloat(), l.longitude.toFloat(), l.altitude.toFloat(),
            l.speed, l.bearing, l.accuracy, sats.toFloat(), age.toFloat(),
        )
    }

    override fun execute(payload: ByteArray): ByteArray {
        val parts = String(payload, Charsets.UTF_8).trim().split(Regex("\\s+"))
        return when (parts[0]) {
            "", "info", "status" -> statusJson().toByteArray()
            "nmea" -> {
                val n = (parts.getOrNull(1)?.toIntOrNull() ?: 40).coerceIn(1, 512)
                nmeaSnapshot(n).joinToString("\r\n").toByteArray(Charsets.UTF_8)
            }
            "nmeasave" -> {
                val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
                val lines = nmeaSnapshot(512)
                if (lines.isEmpty()) {
                    return """{"error":"no NMEA sentences captured yet (need open sky + GPS provider)"}""".toByteArray()
                }
                val f = FileIo.uniqueName(FileIo.outDir(ctx), "gnss", "nmea")
                f.writeText(lines.joinToString("\n"))
                OhlLog.i("gnss", "saved ${lines.size} NMEA sentences -> ${f.name}")
                """{"key":"gnss_location","path":"${f.absolutePath}","sentences":${lines.size},"bytes":${f.length()}}"""
                    .toByteArray(Charsets.UTF_8)
            }
            "nmeaclear" -> {
                synchronized(nmeaLock) { nmeaLines.clear() }
                """{"key":"gnss_location","cleared":true}""".toByteArray()
            }
            "raw", "measurements" -> {
                val n = (parts.getOrNull(1)?.toIntOrNull() ?: 5).coerceIn(1, 16)
                val epochs = rawSnapshot(n)
                val arr = JSONArray()
                for (e in epochs) arr.put(e)
                JSONObject().put("key", key)
                    .put("rawSupported", rawSupported)
                    .put("events", rawEvents)
                    .put("epochs", arr)
                    .toString().toByteArray(Charsets.UTF_8)
            }
            "rawsave", "measurementsave" -> {
                val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
                val epochs = rawSnapshot(16)
                if (epochs.isEmpty()) {
                    return """{"error":"no raw measurements captured yet (API 24+, open sky, GPS on)"}"""
                        .toByteArray()
                }
                val arr = JSONArray()
                for (e in epochs) arr.put(e)
                val body = JSONObject().put("key", key).put("device", Build.MODEL)
                    .put("generatedAt", System.currentTimeMillis()).put("epochs", arr).toString()
                val f = FileIo.uniqueName(FileIo.outDir(ctx), "gnss-raw", "json")
                f.writeText(body)
                OhlLog.i("gnss", "saved ${epochs.size} raw epochs -> ${f.name}")
                """{"key":"gnss_location","path":"${f.absolutePath}","epochs":${epochs.size},"bytes":${f.length()}}"""
                    .toByteArray(Charsets.UTF_8)
            }
            "rawclear" -> {
                synchronized(rawLock) { rawEpochs.clear() }
                rawEvents = 0
                """{"key":"gnss_location","rawCleared":true}""".toByteArray()
            }
            else -> """{"error":"unknown command","cmds":["info","status","nmea [n]","nmeasave","nmeaclear","raw [n]","rawsave","rawclear"]}"""
                .toByteArray()
        }
    }

    override fun statusJson(): String {
        val o = JSONObject()
        o.put("key", key)
        o.put("provider", provider)
        o.put("satellites", sats)
        o.put("enabled", isEnabled)
        o.put("nmeaBuffered", synchronized(nmeaLock) { nmeaLines.size })
        o.put("rawSupported", rawSupported)
        o.put("rawEvents", rawEvents)
        o.put("rawBuffered", synchronized(rawLock) { rawEpochs.size })
        synchronized(rawLock) { rawEpochs.peekLast() }?.optJSONObject("clock")?.let { c ->
            o.put("clockBiasNanos", c.optLong("biasNanos"))
            o.put("clockDriftNanosPerSecond", c.optDouble("driftNanosPerSecond"))
            o.put("clockFullBiasNanos", c.optLong("fullBiasNanos"))
        }
        val l = last.get()
        if (l == null) {
            o.put("fix", false)
        } else {
            o.put("fix", true)
            o.put("lat", l.latitude)
            o.put("lon", l.longitude)
            o.put("alt", l.altitude)
            o.put("speedMs", l.speed.toDouble())
            o.put("bearing", l.bearing.toDouble())
            o.put("accuracyM", l.accuracy.toDouble())
            o.put("ageSeconds", (System.currentTimeMillis() - l.time) / 1000.0)
            o.put("providerUsed", l.provider)
        }
        return o.toString()
    }
}

/**
 * 0x0F BLE scanner.
 *
 * Ops: scan [ms] | info
 */
@SuppressLint("MissingPermission")
class BleScanModule : HardwareModule {
    override val id: Byte = 0x0F
    override val key: String = "ble_scan"
    override val displayName: String = "BLE scanner"
    override val category: String = "Radio"
    override val description: String =
        "Scan for nearby Bluetooth Low Energy devices with name, address and RSSI. " +
            "Ops: scan [ms] | info"
    override val requiresPermission: String? =
        if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
        else Manifest.permission.ACCESS_FINE_LOCATION
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    @Volatile private var lastCount: Int = 0
    @Volatile private var lastBestRssi: Int = 0

    override fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    override fun start(context: Context): Boolean {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) { lastError = "no bluetooth adapter"; return false }
        if (!adapter.isEnabled) { lastError = "bluetooth is off"; return false }
        return true
    }

    override fun stop() {}

    override fun snapshot(): FloatArray = floatArrayOf(lastCount.toFloat(), lastBestRssi.toFloat())

    override fun execute(payload: ByteArray): ByteArray {
        val parts = String(payload, Charsets.UTF_8).trim().split(Regex("\\s+"))
        return when (parts[0]) {
            "", "info" -> statusJson().toByteArray()
            "scan" -> scan(parts.getOrNull(1)?.toIntOrNull() ?: 1500)
            else -> """{"error":"unknown command","cmds":["scan ms","info"]}""".toByteArray()
        }
    }

    private fun permissionOk(ctx: Context): Boolean = hasPermission(ctx, requiresPermission)

    private fun scan(ms: Int): ByteArray {
        val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
        if (!permissionOk(ctx)) {
            return """{"error":"${requiresPermission} not granted"}""".toByteArray()
        }
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            ?: return """{"error":"no bluetooth adapter"}""".toByteArray()
        if (!adapter.isEnabled) return """{"error":"bluetooth is off"}""".toByteArray()
        val scanner = adapter.bluetoothLeScanner
            ?: return """{"error":"BLE scanner unavailable"}""".toByteArray()

        val found = ConcurrentHashMap<String, JSONObject>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = record(found, result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { record(found, it) }
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val dur = ms.coerceIn(200, 15000)
        return try {
            scanner.startScan(null, settings, cb)
            Thread.sleep(dur.toLong())
            scanner.stopScan(cb)
            lastCount = found.size
            lastBestRssi = found.values.maxOfOrNull { it.optInt("rssi", -999) } ?: 0
            val arr = JSONArray()
            found.values.sortedByDescending { it.optInt("rssi", -999) }.forEach { arr.put(it) }
            OhlLog.i("ble", "scan ${dur}ms -> ${arr.length()} devices")
            JSONObject().put("key", key).put("durationMs", dur)
                .put("count", arr.length()).put("devices", arr).toString().toByteArray()
        } catch (t: Throwable) {
            runCatching { scanner.stopScan(cb) }
            OhlLog.i("ble", "scan failed: ${t.message}")
            """{"error":"${t.message}"}""".toByteArray()
        }
    }

    private fun record(found: ConcurrentHashMap<String, JSONObject>, r: ScanResult) {
        val o = JSONObject()
        o.put("address", r.device.address)
        o.put("rssi", r.rssi)
        // ScanRecord.getDeviceName() is API 33+. BluetoothDevice.name / bondState need
        // BLUETOOTH_CONNECT on S+, and can throw SecurityException — never let that kill a scan.
        val advName = if (Build.VERSION.SDK_INT >= 33) {
            runCatching { r.scanRecord?.deviceName }.getOrNull()
        } else null
        val devName = runCatching { r.device.name }.getOrNull()
        o.put("name", advName ?: devName ?: "")
        o.put("bonded", runCatching {
            r.device.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED
        }.getOrDefault(false))
        r.scanRecord?.let { rec ->
            val uuids = JSONArray()
            rec.serviceUuids?.forEach { uuids.put(it.uuid.toString()) }
            o.put("services", uuids)
        }
        found[r.device.address] = o
    }

    override fun statusJson(): String {
        val ctx = AppCtx.get()
        val adapter = ctx?.let {
            (it.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        }
        return JSONObject().put("key", key)
            .put("available", adapter != null)
            .put("enabled", adapter?.isEnabled == true)
            .put("lastCount", lastCount)
            .put("lastBestRssi", lastBestRssi)
            .toString()
    }
}

/**
 * 0x10 Wi-Fi scanner.
 *
 * Ops: scan [ms] | info
 */
@SuppressLint("MissingPermission")
class WifiScanModule : HardwareModule {
    override val id: Byte = 0x10
    override val key: String = "wifi_scan"
    override val displayName: String = "Wi-Fi scanner"
    override val category: String = "Radio"
    override val description: String =
        "Scan for nearby Wi-Fi access points (SSID, BSSID, RSSI, frequency, security). " +
            "Ops: scan [ms] | info"
    override val requiresPermission: String? = Manifest.permission.ACCESS_FINE_LOCATION
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    @Volatile private var lastCount: Int = 0
    @Volatile private var lastBestRssi: Int = 0

    override fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)

    override fun start(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) { lastError = "no wifi service"; return false }
        if (!wm.isWifiEnabled) { lastError = "wifi is off"; return false }
        return true
    }

    override fun stop() {}

    override fun snapshot(): FloatArray = floatArrayOf(lastCount.toFloat(), lastBestRssi.toFloat())

    override fun execute(payload: ByteArray): ByteArray {
        val parts = String(payload, Charsets.UTF_8).trim().split(Regex("\\s+"))
        return when (parts[0]) {
            "", "info" -> statusJson().toByteArray()
            "scan" -> scan(parts.getOrNull(1)?.toIntOrNull() ?: 1200)
            else -> """{"error":"unknown command","cmds":["scan ms","info"]}""".toByteArray()
        }
    }

    @Suppress("DEPRECATION")
    private fun scan(ms: Int): ByteArray {
        val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
        if (!hasPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) {
            return """{"error":"ACCESS_FINE_LOCATION not granted"}""".toByteArray()
        }
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return """{"error":"no wifi service"}""".toByteArray()
        if (!wm.isWifiEnabled) return """{"error":"wifi is off"}""".toByteArray()
        val dur = ms.coerceIn(200, 15000)
        return try {
            val started = wm.startScan()
            if (!started) {
                OhlLog.i("wifi", "startScan refused (background throttle / wifi toggle)")
            }
            Thread.sleep(dur.toLong())
            val results = wm.scanResults ?: emptyList()
            val arr = JSONArray()
            for (r in results.sortedByDescending { it.level }) {
                val o = JSONObject()
                o.put("ssid", r.SSID ?: "")
                o.put("bssid", r.BSSID ?: "")
                o.put("rssi", r.level)
                o.put("frequencyMhz", r.frequency)
                o.put("capabilities", r.capabilities ?: "")
                arr.put(o)
            }
            lastCount = arr.length()
            lastBestRssi = results.maxOfOrNull { it.level } ?: 0
            OhlLog.i("wifi", "scan ${dur}ms -> ${arr.length()} APs (started=$started)")
            JSONObject().put("key", key).put("durationMs", dur)
                .put("scanStarted", started)
                .put("count", arr.length()).put("accessPoints", arr)
                .apply {
                    if (arr.length() == 0) put(
                        "hint",
                        if (!started) "scan refused: Android throttles background scans; open the app and retry"
                        else "no APs: location services off, or no networks in range"
                    )
                }
                .toString().toByteArray()
        } catch (t: Throwable) {
            OhlLog.i("wifi", "scan failed: ${t.message}")
            """{"error":"${t.message}"}""".toByteArray()
        }
    }

    override fun statusJson(): String {
        val ctx = AppCtx.get()
        val wm = ctx?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return JSONObject().put("key", key)
            .put("available", wm != null)
            .put("enabled", wm?.isWifiEnabled == true)
            .put("lastCount", lastCount)
            .put("lastBestRssi", lastBestRssi)
            .toString()
    }
}

/**
 * 0x13 NFC probe.
 *
 * Android only delivers tag reads to a foreground Activity, so from the daemon this reports
 * adapter presence/state; tag payload handoff is a later, activity-coupled feature.
 */
class NfcModule : HardwareModule {
    override val id: Byte = 0x13
    override val key: String = "nfc_probe"
    override val displayName: String = "NFC probe"
    override val category: String = "Radio"
    override val description: String =
        "NFC adapter presence and enabled state. Tag reads require a foreground activity and " +
            "are not exposed from the background daemon."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    override fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)

    override fun start(context: Context): Boolean {
        val a = android.nfc.NfcAdapter.getDefaultAdapter(context)
        if (a == null) { lastError = "no NFC adapter"; return false }
        return true
    }

    override fun stop() {}

    override fun snapshot(): FloatArray {
        val ctx = AppCtx.get() ?: return FloatArray(0)
        val a = android.nfc.NfcAdapter.getDefaultAdapter(ctx)
        return floatArrayOf(if (a?.isEnabled == true) 1f else 0f)
    }

    override fun execute(payload: ByteArray): ByteArray = statusJson().toByteArray()

    override fun statusJson(): String {
        val ctx = AppCtx.get()
        val a = ctx?.let { android.nfc.NfcAdapter.getDefaultAdapter(it) }
        return JSONObject().put("key", key)
            .put("present", a != null)
            .put("enabled", a?.isEnabled == true)
            .put("note", "tag reads need a foreground activity")
            .toString()
    }
}

object RadioRegistrar {
    fun registerAll() {
        ModuleRegistry.registerIfAbsent(GnssModule())
        ModuleRegistry.registerIfAbsent(BleScanModule())
        ModuleRegistry.registerIfAbsent(WifiScanModule())
        ModuleRegistry.registerIfAbsent(NfcModule())
    }
}
