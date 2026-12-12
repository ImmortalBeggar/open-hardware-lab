package com.openhwlab.modules

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.FileIo
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import com.openhwlab.core.OhlLog
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * 0x0E Camera as a photometer / motion sensor.
 *
 * Opens the rear camera offscreen (Camera2 + YUV ImageReader), grabs a few small frames and
 * reports mean luminance (lux proxy we cannot calibrate without a reference) plus frame-to-frame
 * motion energy. This makes the camera usable from a shell without a preview surface.
 *
 * Ops: info | luma [cameraId] [frames] | motion [cameraId] [frames]
 */
@SuppressLint("MissingPermission")
class CameraLumaModule : HardwareModule {
    override val id: Byte = 0x0E
    override val key: String = "camera_luma"
    override val displayName: String = "Camera luminance / motion"
    override val category: String = "Sensor"
    override val description: String =
        "Captures small offscreen frames and reports mean luminance and motion energy. " +
            "Ops: info | luma [cameraId] [frames] | motion [cameraId] [frames]"
    override val requiresPermission: String? = Manifest.permission.CAMERA
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    @Volatile private var lastLuma: Float = 0f
    @Volatile private var lastMotion: Float = 0f

    override fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    override fun start(context: Context): Boolean {
        if (!hasPermission(context, Manifest.permission.CAMERA)) {
            lastError = "CAMERA not granted"
            return false
        }
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        if (cm.cameraIdList.isEmpty()) { lastError = "no cameras"; return false }
        return true
    }

    override fun stop() {}

    override fun snapshot(): FloatArray = floatArrayOf(lastLuma, lastMotion)

    override fun execute(payload: ByteArray): ByteArray {
        val parts = String(payload, Charsets.UTF_8).trim().split(Regex("\\s+"))
        val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
        if (!hasPermission(ctx, Manifest.permission.CAMERA)) {
            return """{"error":"CAMERA not granted"}""".toByteArray()
        }
        return when (parts[0]) {
            "", "info" -> statusJson().toByteArray()
            "luma", "motion" -> {
                val id = parts.getOrNull(1)?.takeIf { it != "back" && it != "front" } ?: defaultCamera(ctx)
                val frames = (parts.getOrNull(2)?.toIntOrNull() ?: 5).coerceIn(2, 30)
                sample(ctx, id, frames)
            }
            "capture", "photo" -> {
                val id = parts.getOrNull(1)?.takeIf { it != "back" && it != "front" } ?: defaultCamera(ctx)
                capture(ctx, id)
            }
            else -> """{"error":"unknown command","cmds":["info","luma [id] [frames]","motion [id] [frames]","capture [id]"]}""".toByteArray()
        }
    }

    /**
     * Take a single still JPEG and write it to the daemon's output dir.
     * Termux fetches it with: ohl.py pull <path>
     */
    private fun capture(ctx: Context, cameraId: String): ByteArray {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        var ht: HandlerThread? = null
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        val done = CountDownLatch(1)
        val saved = AtomicReference<JSONObject?>(null)
        return try {
            ht = HandlerThread("ohl-camera-shot").also { it.start() }
            val handler = Handler(ht.looper)
            val char = cm.getCameraCharacteristics(cameraId)
            val map = char.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.JPEG)
            // Prefer something crisp but bounded so the transfer stays quick.
            val frame = sizes?.filter { it.width <= 1920 && it.height <= 1920 }
                ?.maxByOrNull { it.width.toLong() * it.height }
                ?: sizes?.minByOrNull { it.width.toLong() * it.height }
                ?: android.util.Size(1280, 960)
            reader = ImageReader.newInstance(frame.width, frame.height, ImageFormat.JPEG, 1)
            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage()
                if (img != null) {
                    try {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        val dir = FileIo.outDir(ctx)
                        val f = FileIo.uniqueName(dir, "cam", "jpg")
                        f.writeBytes(bytes)
                        saved.set(JSONObject()
                            .put("key", key).put("path", f.absolutePath)
                            .put("bytes", f.length()).put("cameraId", cameraId)
                            .put("width", img.width).put("height", img.height))
                        OhlLog.i("camera", "captured ${f.name} (${f.length()} bytes)")
                    } finally {
                        img.close()
                    }
                }
                done.countDown()
            }, handler)

            val opened = CountDownLatch(1)
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) { device = cam; opened.countDown() }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); opened.countDown() }
                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close(); lastError = "camera error $error"; opened.countDown()
                }
            }, handler)
            if (!opened.await(4, TimeUnit.SECONDS) || device == null) {
                return """{"error":"camera open timeout/${lastError ?: "unknown"}"}""".toByteArray()
            }
            val dev = device!!
            val configured = CountDownLatch(1)
            dev.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    req.addTarget(reader.surface)
                    runCatching { s.capture(req.build(), null, handler) }
                    configured.countDown()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { configured.countDown() }
            }, handler)
            if (!configured.await(4, TimeUnit.SECONDS)) {
                return """{"error":"capture session timeout"}""".toByteArray()
            }
            done.await(8, TimeUnit.SECONDS)
            saved.get()?.toString()?.toByteArray()
                ?: """{"error":"no frame received"}""".toByteArray()
        } catch (t: Throwable) {
            lastError = t.message
            OhlLog.i("camera", "capture failed: ${t.message}")
            """{"error":"${t.message}"}""".toByteArray()
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { ht?.quitSafely() }
        }
    }

    private fun defaultCamera(ctx: Context): String {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (cid in cm.cameraIdList) {
            val facing = cm.getCameraCharacteristics(cid).get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return cid
        }
        return cm.cameraIdList.firstOrNull() ?: "0"
    }

    override fun statusJson(): String {
        val ctx = AppCtx.get()
        val arr = JSONArray()
        ctx?.let {
            val cm = it.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (cid in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(cid)
                val o = JSONObject()
                o.put("id", cid)
                o.put("facing", when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    else -> "external"
                })
                o.put("flash", c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true)
                arr.put(o)
            }
        }
        return JSONObject().put("key", key)
            .put("cameras", arr)
            .put("lastLuma", lastLuma)
            .put("lastMotion", lastMotion)
            .toString()
    }

    /** Open the camera, collect [frames] Y frames, compute luma + motion energy. */
    private fun sample(ctx: Context, cameraId: String, frames: Int): ByteArray {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        OhlLog.i("camera", "sampling camera $cameraId, $frames frames")
        var ht: HandlerThread? = null
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        val done = CountDownLatch(1)
        val got = AtomicInteger(0)
        val lumaSum = AtomicLong(0L)   // luma * 1000
        val motionSum = AtomicLong(0L) // motion * 1000
        val prev = AtomicReference<ByteArray?>(null)
        return try {
            ht = HandlerThread("ohl-camera").also { it.start() }
            val handler = Handler(ht.looper)
            // 160x120 is not guaranteed; pick the smallest supported YUV size instead.
            val char = cm.getCameraCharacteristics(cameraId)
            val map = char.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            val frame = sizes?.filter { it.width >= 160 && it.height >= 120 }
                ?.minByOrNull { it.width.toLong() * it.height }
                ?: sizes?.minByOrNull { it.width.toLong() * it.height }
                ?: android.util.Size(640, 480)
            val fw = frame.width
            val fh = frame.height
            reader = ImageReader.newInstance(fw, fh, ImageFormat.YUV_420_888, 4)
            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage()
                if (img != null) {
                    try {
                        val y = img.planes[0]
                        val buf = y.buffer
                        val n = buf.remaining()
                        val cur = ByteArray(n)
                        buf.get(cur)
                        var sum = 0L
                        for (b in cur) sum += (b.toInt() and 0xFF)
                        lumaSum.addAndGet((sum * 1000L) / n)
                        val p = prev.getAndSet(cur)
                        if (p != null && p.size == cur.size) {
                            var d = 0L
                            var i = 0
                            while (i < cur.size) {
                                d += abs((cur[i].toInt() and 0xFF) - (p[i].toInt() and 0xFF)).toLong()
                                i += 4
                            }
                            motionSum.addAndGet((d * 1000L) / (cur.size / 4))
                        }
                        if (got.incrementAndGet() >= frames) done.countDown()
                    } finally {
                        img.close()
                    }
                }
            }, handler)

            val opened = CountDownLatch(1)
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) { device = cam; opened.countDown() }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); opened.countDown() }
                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close(); lastError = "camera error $error"; opened.countDown()
                }
            }, handler)
            if (!opened.await(4, TimeUnit.SECONDS) || device == null) {
                return """{"error":"camera open timeout/${lastError ?: "unknown"}"}""".toByteArray()
            }
            val dev = device!!
            val configured = CountDownLatch(1)
            dev.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    req.addTarget(reader.surface)
                    val builder = req.build()
                    runCatching { s.setRepeatingRequest(builder, null, handler) }
                    configured.countDown()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { configured.countDown() }
            }, handler)
            if (!configured.await(4, TimeUnit.SECONDS)) {
                return """{"error":"capture session timeout"}""".toByteArray()
            }
            done.await(6, TimeUnit.SECONDS)
            val fc = got.get().coerceAtLeast(1)
            val luma = ((lumaSum.get().toDouble() / 1000.0) / fc).toFloat()
            val motion = if (fc > 1) ((motionSum.get().toDouble() / 1000.0) / (fc - 1)).toFloat() else 0f
            lastLuma = luma
            lastMotion = motion
            val zero = got.get() == 0
            if (zero) {
                OhlLog.i("camera", "no frames: camera blocked (foregroundServiceType=camera, " +
                    "permission, or camera held by another app)")
            } else {
                OhlLog.i("camera", "luma=${"%.1f".format(luma)} motion=${"%.2f".format(motion)}")
            }
            JSONObject().put("key", key).put("mode", "luma_motion")
                .put("cameraId", cameraId)
                .put("frameWidth", fw)
                .put("frameHeight", fh)
                .put("frames", got.get())
                .put("meanLuma", luma)
                .put("luma0to255", luma)
                .put("motionEnergy", motion)
                .apply { if (zero) put("hint", "no frames: check camera FGS type / permission / other app using camera") }
                .toString().toByteArray()
        } catch (t: Throwable) {
            lastError = t.message
            OhlLog.i("camera", "sample failed: ${t.message}")
            """{"error":"${t.message}"}""".toByteArray()
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { ht?.quitSafely() }
        }
    }
}

/**
 * 0x12 USB host / OTG — enumerate devices and actually talk to endpoints.
 *
 * Ops:
 *   list | info                          enumerate devices with bulk endpoints
 *   permission <n|vid:pid>               request system USB access (dialog)
 *   open <n|vid:pid> [interface]         claim interface, locate bulk IN/OUT
 *   read [bytes] [timeoutMs]             bulk IN transfer -> hex + ascii
 *   write text <string>                  bulk OUT transfer (UTF-8)
 *   write hex <0011aaff...>              bulk OUT transfer (raw bytes)
 *   control <reqType> <req> <value> <index> <len|hex|->  raw control transfer
 *   close                                release interface + connection
 *   status                               current open state
 */
class UsbHostModule : HardwareModule {
    override val id: Byte = 0x12
    override val key: String = "usb_host"
    override val displayName: String = "USB host / OTG"
    override val category: String = "Bus"
    override val description: String =
        "Enumerate USB devices over OTG and run bulk IN/OUT or control transfers. " +
            "Ops: list | permission | open | read | write | control | close | status"
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    private var conn: UsbDeviceConnection? = null
    private var opened: UsbDevice? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var claimedIf: Int = -1

    @Volatile private var permissionResult: Boolean? = null

    override fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)

    override fun start(context: Context): Boolean {
        if (context.getSystemService(Context.USB_SERVICE) as? UsbManager == null) {
            lastError = "no usb service"; return false
        }
        return true
    }

    override fun stop() { closeConnection() }

    override fun snapshot(): FloatArray {
        val ctx = AppCtx.get() ?: return FloatArray(0)
        val um = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return FloatArray(0)
        return floatArrayOf(um.deviceList.size.toFloat())
    }

    override fun execute(payload: ByteArray): ByteArray = synchronized(this) {
        val raw = String(payload, Charsets.UTF_8).trim()
        val parts = raw.split(Regex("\\s+"))
        val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
        when (parts[0]) {
            "", "list", "info" -> listJson(ctx).toByteArray()
            "permission", "perm" -> requestPermission(ctx, parts.getOrNull(1))
            "open" -> openDevice(ctx, parts.getOrNull(1), parts.getOrNull(2))
            "read" -> bulkRead(
                parts.getOrNull(1)?.toIntOrNull() ?: 512,
                parts.getOrNull(2)?.toIntOrNull() ?: 1000,
            )
            "write" -> bulkWrite(raw)
            "control" -> control(raw)
            "close" -> { closeConnection(); """{"key":"$key","open":false}""".toByteArray() }
            "status" -> statusJson().toByteArray()
            else -> """{"error":"unknown command","cmds":["list","permission","open","read","write","control","close","status"]}"""
                .toByteArray()
        }
    }

    private fun usbManager(ctx: Context): UsbManager? =
        ctx.getSystemService(Context.USB_SERVICE) as? UsbManager

    private fun devices(um: UsbManager): List<UsbDevice> =
        um.deviceList.values.sortedBy { it.deviceId }

    private fun resolveDevice(um: UsbManager, sel: String?): UsbDevice? {
        val list = devices(um)
        if (sel.isNullOrBlank()) return list.firstOrNull()
        sel.toIntOrNull()?.let { return list.getOrNull(it) }
        val m = Regex("^([0-9a-fA-F]{1,4}):([0-9a-fA-F]{1,4})$").find(sel)
        if (m != null) {
            val vid = m.groupValues[1].toInt(16)
            val pid = m.groupValues[2].toInt(16)
            return list.firstOrNull { it.vendorId == vid && it.productId == pid }
        }
        return list.firstOrNull { it.deviceName == sel }
    }

    private fun requestPermission(ctx: Context, sel: String?): ByteArray {
        val um = usbManager(ctx) ?: return """{"error":"no usb service"}""".toByteArray()
        val dev = resolveDevice(um, sel) ?: return """{"error":"no matching USB device"}""".toByteArray()
        if (um.hasPermission(dev)) {
            return """{"key":"$key","device":"${dev.deviceName}","permission":true}""".toByteArray()
        }
        permissionResult = null
        val action = "com.openhwlab.USB_PERMISSION"
        var registered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action != action) return
                permissionResult = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (registered) { registered = false; runCatching { c?.unregisterReceiver(this) } }
            }
        }
        val filter = IntentFilter(action)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
        } catch (t: Throwable) {
            return """{"error":"registerReceiver failed: ${t.message}"}""".toByteArray()
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(action).setPackage(ctx.packageName), flags
        )
        um.requestPermission(dev, pi)
        // The system dialog needs a human; wait up to 25 s for the answer.
        val deadline = System.currentTimeMillis() + 25_000
        while (permissionResult == null && System.currentTimeMillis() < deadline) {
            runCatching { Thread.sleep(50) }
        }
        if (registered) { registered = false; runCatching { ctx.unregisterReceiver(receiver) } }
        val granted = permissionResult ?: um.hasPermission(dev)
        return """{"key":"$key","device":"${dev.deviceName}","permission":$granted}""".toByteArray()
    }

    private fun openDevice(ctx: Context, sel: String?, ifaceOpt: String?): ByteArray {
        closeConnection()
        val um = usbManager(ctx) ?: return """{"error":"no usb service"}""".toByteArray()
        val dev = resolveDevice(um, sel) ?: return """{"error":"no matching USB device"}""".toByteArray()
        if (!um.hasPermission(dev)) {
            val hint = sel ?: "0"
            return """{"error":"USB permission not granted; run: usb permission $hint"}""".toByteArray()
        }
        val c = um.openDevice(dev) ?: return """{"error":"openDevice failed for ${dev.deviceName}"}""".toByteArray()
        val only = ifaceOpt?.toIntOrNull()
        var bestIf = -1; var bestIn: UsbEndpoint? = null; var bestOut: UsbEndpoint? = null
        var fallbackIf = -1; var fallbackIn: UsbEndpoint? = null; var fallbackOut: UsbEndpoint? = null
        for (i in 0 until dev.interfaceCount) {
            if (only != null && i != only) continue
            val f = dev.getInterface(i)
            var ein: UsbEndpoint? = null
            var eout: UsbEndpoint? = null
            for (e in 0 until f.endpointCount) {
                val ep = f.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN && ein == null) ein = ep
                if (ep.direction == UsbConstants.USB_DIR_OUT && eout == null) eout = ep
            }
            if (ein != null && eout != null) { bestIf = i; bestIn = ein; bestOut = eout; break }
            if ((ein != null || eout != null) && fallbackIf < 0) {
                fallbackIf = i; fallbackIn = ein; fallbackOut = eout
            }
        }
        val chosenIf = if (bestIf >= 0) bestIf else fallbackIf
        if (chosenIf < 0) {
            runCatching { c.close() }
            return """{"error":"device has no bulk endpoints"}""".toByteArray()
        }
        val inEp = if (bestIf >= 0) bestIn else fallbackIn
        val outEp = if (bestIf >= 0) bestOut else fallbackOut
        val iface = dev.getInterface(chosenIf)
        val claimed = runCatching { c.claimInterface(iface, true) }.getOrDefault(false)
        if (!claimed) {
            runCatching { c.close() }
            return """{"error":"claimInterface($chosenIf) failed"}""".toByteArray()
        }
        conn = c; opened = dev; epIn = inEp; epOut = outEp; claimedIf = chosenIf
        OhlLog.i("usb", "opened ${dev.deviceName} if=$chosenIf in=${inEp?.address} out=${outEp?.address}")
        return statusJson().toByteArray()
    }

    private fun bulkRead(requested: Int, timeoutMs: Int): ByteArray {
        val c = conn ?: return """{"error":"no device open; run: usb open <n>"}""".toByteArray()
        val ep = epIn ?: return """{"error":"no bulk IN endpoint"}""".toByteArray()
        val n = requested.coerceIn(1, 65536)
        val buf = ByteArray(n)
        val got = runCatching {
            c.bulkTransfer(ep, buf, n, timeoutMs.coerceIn(1, 60000))
        }.getOrElse { lastError = it.message; -1 }
        if (got < 0) {
            return """{"error":"bulk IN failed or timed out","timeoutMs":$timeoutMs}""".toByteArray()
        }
        val show = minOf(got, 8192)
        val o = JSONObject()
            .put("key", key)
            .put("bytes", got)
            .put("hex", hexOf(buf, show))
            .put("ascii", asciiOf(buf, show))
            .put("truncated", got > show)
        return o.toString().toByteArray()
    }

    private fun bulkWrite(raw: String): ByteArray {
        val c = conn ?: return """{"error":"no device open; run: usb open <n>"}""".toByteArray()
        val ep = epOut ?: return """{"error":"no bulk OUT endpoint"}""".toByteArray()
        val parts = raw.split(Regex("\\s+"), limit = 3)
        val mode = parts.getOrNull(1) ?: "text"
        val data: ByteArray = if (mode == "hex") {
            val hx = (parts.getOrNull(2) ?: "").replace(Regex("[^0-9a-fA-F]"), "")
            if (hx.isEmpty() || hx.length % 2 != 0) {
                return """{"error":"hex payload must have an even number of digits"}""".toByteArray()
            }
            ByteArray(hx.length / 2) { hx.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } else {
            (parts.getOrNull(2) ?: "").toByteArray(Charsets.UTF_8)
        }
        if (data.isEmpty()) return """{"error":"nothing to write"}""".toByteArray()
        val sent = runCatching {
            c.bulkTransfer(ep, data, data.size, 2000)
        }.getOrElse { lastError = it.message; -1 }
        if (sent < 0) return """{"error":"bulk OUT failed"}""".toByteArray()
        return """{"key":"$key","requested":${data.size},"sent":$sent,"hex":"${hexOf(data, minOf(data.size, 256))}"}"""
            .toByteArray()
    }

    private fun control(raw: String): ByteArray {
        val c = conn ?: return """{"error":"no device open; run: usb open <n>"}""".toByteArray()
        val p = raw.split(Regex("\\s+"))
        fun num(s: String?): Int? = s?.let {
            if (it.startsWith("0x") || it.startsWith("0X")) it.substring(2).toIntOrNull(16)
            else it.toIntOrNull()
        }
        val reqType = num(p.getOrNull(1))
            ?: return """{"error":"usage: control <reqType> <req> <value> <index> <len|hex|->"}""".toByteArray()
        val req = num(p.getOrNull(2)) ?: 0
        val value = num(p.getOrNull(3)) ?: 0
        val index = num(p.getOrNull(4)) ?: 0
        val arg = p.getOrNull(5) ?: "-"
        val isIn = (reqType and 0x80) != 0
        val buf: ByteArray
        if (isIn) {
            buf = ByteArray((arg.toIntOrNull() ?: 64).coerceIn(1, 4096))
        } else {
            val hx = arg.replace(Regex("[^0-9a-fA-F]"), "")
            if (hx.length % 2 != 0) return """{"error":"odd hex length"}""".toByteArray()
            buf = ByteArray(hx.length / 2) { hx.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        val n = runCatching {
            c.controlTransfer(reqType, req, value, index, buf, buf.size, 2000)
        }.getOrElse { lastError = it.message; -1 }
        if (n < 0) return """{"error":"control transfer failed"}""".toByteArray()
        return """{"key":"$key","transferred":$n,"hex":"${hexOf(buf, minOf(n, 256))}"}""".toByteArray()
    }

    private fun closeConnection() {
        val c = conn
        val d = opened
        val ifIdx = claimedIf
        conn = null; opened = null; epIn = null; epOut = null; claimedIf = -1
        if (c != null) {
            if (d != null && ifIdx >= 0) {
                runCatching { c.releaseInterface(d.getInterface(ifIdx)) }
            }
            runCatching { c.close() }
        }
    }

    private fun hexOf(b: ByteArray, n: Int): String {
        val sb = StringBuilder(n * 2)
        for (i in 0 until n) sb.append(String.format("%02x", b[i].toInt() and 0xFF))
        return sb.toString()
    }

    private fun asciiOf(b: ByteArray, n: Int): String {
        val sb = StringBuilder(n)
        for (i in 0 until n) {
            val v = b[i].toInt() and 0xFF
            sb.append(if (v in 32..126 || v == 10 || v == 13 || v == 9) v.toChar() else '.')
        }
        return sb.toString()
    }

    private fun listJson(ctx: Context): String {
        val um = usbManager(ctx) ?: return """{"error":"no usb service"}"""
        val arr = JSONArray()
        var idx = 0
        for (d in devices(um)) {
            val o = JSONObject()
            o.put("index", idx++)
            o.put("name", d.deviceName)
            o.put("vendorId", d.vendorId)
            o.put("productId", d.productId)
            o.put("deviceClass", d.deviceClass)
            o.put("deviceSubclass", d.deviceSubclass)
            o.put("interfaceCount", d.interfaceCount)
            o.put("permissionGranted", um.hasPermission(d))
            val ifs = JSONArray()
            for (i in 0 until d.interfaceCount) {
                val f = d.getInterface(i)
                val eps = JSONArray()
                for (e in 0 until f.endpointCount) {
                    val ep = f.getEndpoint(e)
                    eps.put(JSONObject()
                        .put("address", ep.address)
                        .put("type", ep.type)
                        .put("direction", if (ep.direction == UsbConstants.USB_DIR_IN) "in" else "out")
                        .put("maxPacket", ep.maxPacketSize))
                }
                ifs.put(JSONObject().put("index", i).put("class", f.interfaceClass)
                    .put("subclass", f.interfaceSubclass).put("endpoints", eps))
            }
            o.put("interfaces", ifs)
            arr.put(o)
        }
        return JSONObject().put("key", key).put("count", arr.length())
            .put("devices", arr).toString()
    }

    override fun statusJson(): String {
        val d = opened
        if (d == null || conn == null) {
            return JSONObject().put("key", key).put("open", false).toString()
        }
        return JSONObject().put("key", key).put("open", true)
            .put("device", d.deviceName)
            .put("vendorId", d.vendorId).put("productId", d.productId)
            .put("interface", claimedIf)
            .put("bulkIn", epIn?.address).put("bulkOut", epOut?.address)
            .toString()
    }
}

/**
 * 0x14 Haptics / vibration actuator.
 *
 * Ops: pulse [ms] [amplitude 1..255] | pattern <a,b,c...> | stop | info
 */
class HapticsModule : HardwareModule {
    override val id: Byte = 0x14
    override val key: String = "haptics"
    override val displayName: String = "Haptics / vibration"
    override val category: String = "Actuator"
    override val description: String =
        "Drive the vibration motor. Ops: pulse [ms] [amp] | pattern a,b,c | stop | info"
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    override fun isSupported(context: Context): Boolean {
        val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
        return v?.hasVibrator() == true
    }

    override fun start(context: Context): Boolean = isSupported(context)
    override fun stop() {
        val ctx = AppCtx.get() ?: return
        val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
        runCatching { v?.cancel() }
    }

    override fun snapshot(): FloatArray = FloatArray(0)

    override fun execute(payload: ByteArray): ByteArray {
        val ctx = AppCtx.get() ?: return """{"error":"no context"}""".toByteArray()
        val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            ?: return """{"error":"no vibrator"}""".toByteArray()
        val parts = String(payload, Charsets.UTF_8).trim().split(Regex("\\s+"))
        return try {
            when (parts[0]) {
                "", "info" -> statusJson().toByteArray()
                "pulse" -> {
                    val ms = (parts.getOrNull(1)?.toLongOrNull() ?: 200L).coerceIn(10, 10000)
                    if (Build.VERSION.SDK_INT >= 26) {
                        val amp = (parts.getOrNull(2)?.toIntOrNull() ?: 200).coerceIn(1, 255)
                        v.vibrate(android.os.VibrationEffect.createOneShot(ms, amp))
                    } else {
                        @Suppress("DEPRECATION")
                        v.vibrate(ms)
                    }
                    """{"key":"$key","pulseMs":$ms}""".toByteArray()
                }
                "pattern" -> {
                    val longs = (parts.getOrNull(1) ?: "").split(",")
                        .mapNotNull { it.trim().toLongOrNull() }
                    if (longs.isEmpty()) return """{"error":"pattern needs commas"}""".toByteArray()
                    v.vibrate(longs.toLongArray(), -1)
                    """{"key":"$key","steps":${longs.size}}""".toByteArray()
                }
                "stop" -> { v.cancel(); """{"key":"$key","stopped":true}""".toByteArray() }
                else -> """{"error":"unknown command","cmds":["pulse ms amp","pattern a,b","stop","info"]}""".toByteArray()
            }
        } catch (t: Throwable) {
            lastError = t.message
            """{"error":"${t.message}"}""".toByteArray()
        }
    }

    override fun statusJson(): String {
        val ctx = AppCtx.get()
        val v = ctx?.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
        return JSONObject().put("key", key)
            .put("hasVibrator", v?.hasVibrator() == true)
            .put("hasAmplitude", Build.VERSION.SDK_INT >= 26 && v?.hasAmplitudeControl() == true)
            .toString()
    }
}

/**
 * 0x15 Text-to-speech.
 *
 * TTS is asynchronous to initialise and speaks on its own queue, so this module is best-effort
 * and reports readiness rather than blocking.
 *
 * Ops: say <text...> | stop | info
 */
class TtsModule : HardwareModule {
    override val id: Byte = 0x15
    override val key: String = "tts"
    override val displayName: String = "Text to speech"
    override val category: String = "Actuator"
    override val description: String = "Speak text via the system TTS engine. Ops: say <text> | stop | info"
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = false
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    @Volatile private var tts: android.speech.tts.TextToSpeech? = null
    @Volatile private var ready: Boolean = false
    @Volatile private var lastSpoken: String = ""

    override fun isSupported(context: Context): Boolean = true

    override fun start(context: Context): Boolean {
        if (tts != null) return true
        return try {
            val t = android.speech.tts.TextToSpeech(context) { status ->
                ready = status == android.speech.tts.TextToSpeech.SUCCESS
            }
            t.setLanguage(java.util.Locale.US)
            tts = t
            true
        } catch (t: Throwable) {
            lastError = t.message
            false
        }
    }

    override fun stop() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    override fun snapshot(): FloatArray = floatArrayOf(if (ready) 1f else 0f)

    override fun execute(payload: ByteArray): ByteArray {
        val cmd = String(payload, Charsets.UTF_8).trim()
        val t = tts
        return when {
            cmd.isEmpty() || cmd == "info" -> statusJson().toByteArray()
            cmd == "stop" -> { runCatching { t?.stop() }; """{"key":"$key","stopped":true}""".toByteArray() }
            cmd.startsWith("say ") -> {
                if (t == null || !ready) return """{"error":"TTS not ready"}""".toByteArray()
                val text = cmd.removePrefix("say ").trim()
                if (text.isEmpty()) return """{"error":"empty text"}""".toByteArray()
                t.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "ohl")
                lastSpoken = text
                """{"key":"$key","speaking":true,"chars":${text.length}}""".toByteArray()
            }
            else -> """{"error":"unknown command","cmds":["say <text>","stop","info"]}""".toByteArray()
        }
    }

    override fun statusJson(): String = JSONObject().put("key", key)
        .put("ready", ready)
        .put("lastChars", lastSpoken.length)
        .put("engines", runCatching {
            val ctx = AppCtx.get() ?: return@runCatching 0
            ctx.packageManager.queryIntentServices(
                android.content.Intent("android.intent.action.TTS_SERVICE"), 0
            ).size
        }.getOrDefault(0))
        .toString()
}

object HardwareIoRegistrar {
    fun registerAll() {
        ModuleRegistry.registerIfAbsent(CameraLumaModule())
        ModuleRegistry.registerIfAbsent(UsbHostModule())
        ModuleRegistry.registerIfAbsent(HapticsModule())
        ModuleRegistry.registerIfAbsent(TtsModule())
        ModuleRegistry.registerIfAbsent(SpeechToTextModule())
        ModuleRegistry.registerIfAbsent(DisplayMatrixModule())
        ModuleRegistry.registerIfAbsent(TouchInputModule())
    }
}
