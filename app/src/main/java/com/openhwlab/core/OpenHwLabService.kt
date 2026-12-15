package com.openhwlab.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.openhwlab.modules.ComputeRegistrar
import com.openhwlab.modules.DynamicSensorRegistrar
import com.openhwlab.modules.HardwareIoRegistrar
import com.openhwlab.modules.RadioRegistrar
import com.openhwlab.modules.SystemModuleRegistrar
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Open Hardware Lab daemon.
 *
 * Transport: TCP on 127.0.0.1:47820 (loopback only).
 * Why not a Unix socket: Android SELinux denies cross-app access to another app's abstract
 * Unix socket, so Termux got EACCES (Errno 13). Loopback TCP + a token works from any shell.
 *
 * The first frame on every connection must be OP_HELLO with the token as payload.
 */
class OpenHwLabService : Service() {

    companion object {
        const val ACTION_START = "com.openhwlab.action.START"
        const val ACTION_STOP = "com.openhwlab.action.STOP"
        const val ACTION_PANIC = "com.openhwlab.action.DONT_PANIC"
        const val ACTION_RESET_PANIC = "com.openhwlab.action.RESET_PANIC"
        const val ACTION_REFRESH_TYPES = "com.openhwlab.action.REFRESH_TYPES"
        const val ACTION_APPLY_DEFAULTS = "com.openhwlab.action.APPLY_DEFAULTS"
        const val EXTRA_BOOT_DEFAULTS = "boot_defaults"
        const val CHANNEL_ID = "ohl_daemon"
        const val NOTIF_ID = 42
        const val PORT = 47820

        @Volatile var running: Boolean = false
            private set
        @Volatile var lastClient: String = "-"
            private set
        val requestsServed = AtomicLong(0)
        val activeStreams = java.util.concurrent.atomic.AtomicInteger(0)

        fun start(ctx: Context, bootDefaults: Boolean = false) {
            val i = Intent(ctx, OpenHwLabService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BOOT_DEFAULTS, bootDefaults)
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, OpenHwLabService::class.java).apply { action = ACTION_STOP })
        }

        /** Apply safe defaults even when the daemon is already running. */
        fun applyDefaults(ctx: Context) {
            val i = Intent(ctx, OpenHwLabService::class.java).apply { action = ACTION_APPLY_DEFAULTS }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /**
         * Re-apply foreground-service types after the user grants CAMERA / RECORD_AUDIO.
         * Android 14+ lets a foreground service use camera/mic from the background only if
         * its type mask includes them, and the type must be added while the app is visible.
         */
        fun refreshForegroundTypes(ctx: Context) {
            if (Build.VERSION.SDK_INT < 29) return
            runCatching {
                ctx.startService(Intent(ctx, OpenHwLabService::class.java).apply { action = ACTION_REFRESH_TYPES })
            }
        }
    }

    private val alive = AtomicBoolean(false)
    // Each connection owns a thread for its lifetime, and a consent prompt can park one for
    // up to half a minute. 8 slots leaves room for a shell, the web bridge and a few streams.
    private val ioPool = Executors.newFixedThreadPool(8) { r -> Thread(r, "ohl-io").apply { isDaemon = true } }
    @Volatile private var server: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var startError: String? = null

    override fun onCreate() {
        super.onCreate()
        AppCtx.init(applicationContext)
        // A stale DON'T PANIC must not lock the daemon out forever: a brand-new process
        // always starts in the armed (non-panicked) state. Explicit panic within a running
        // session still holds until RESET.
        if (DontPanicController.isPanicked.get()) {
            DontPanicController.resetPanicState()
            OhlLog.i("svc", "cleared stale panic state on fresh start")
        }
        ensureChannel()
        startForegroundCompat(buildNotification("Starting…"))
        registerModulesOnce()
        val token = TokenStore.token(applicationContext)
        TokenStore.writeToDownloads(applicationContext, token)
        if (alive.compareAndSet(false, true)) startServer()
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                OhlLog.i("svc", "stop requested")
                shutdownService()
                return START_NOT_STICKY
            }
            ACTION_PANIC -> {
                DontPanicController.triggerDontPanic()
                OhlLog.i("svc", "DON'T PANIC")
                notifyStatus("DON'T PANIC: halted. Tap RESET to re-enable.")
                return START_STICKY
            }
            ACTION_RESET_PANIC -> {
                DontPanicController.resetPanicState()
                OhlLog.i("svc", "panic reset")
                notifyStatus("Ready • ${ModuleRegistry.enabledCount()} modules on")
                return START_STICKY
            }
            ACTION_REFRESH_TYPES -> {
                startForegroundCompat(buildNotification("Active • ${ModuleRegistry.enabledCount()} modules"))
                OhlLog.i("svc", "foreground types refreshed")
                return START_STICKY
            }
            ACTION_APPLY_DEFAULTS -> {
                applyDefaultLoadout()
                notifyStatus("Active • ${ModuleRegistry.enabledCount()} modules on")
                return START_STICKY
            }
            else -> {
                val boot = intent?.getBooleanExtra(EXTRA_BOOT_DEFAULTS, false) ?: false
                if (boot) applyDefaultLoadout()
                val port = server?.localPort ?: -1
                notifyStatus("Active • 127.0.0.1:$port • ${ModuleRegistry.enabledCount()} modules")
                OhlLog.i("svc", "started, port=$port, modules=${ModuleRegistry.all().size}")
            }
        }
        return START_STICKY
    }

    private fun registerModulesOnce() {
        // Registrars are idempotent (registerIfAbsent), so always run all five: the UI may
        // have registered only a subset before the service started.
        SystemModuleRegistrar.registerAll()
        ComputeRegistrar.registerAll()
        RadioRegistrar.registerAll()
        HardwareIoRegistrar.registerAll()
        DynamicSensorRegistrar.registerAll(applicationContext)
        OhlLog.i("svc", "registered ${ModuleRegistry.all().size} modules")
    }

    private fun applyDefaultLoadout() {
        val ctx = applicationContext
        val totalMb = ElasticHardwareProbe.totalRamMb(ctx)
        val lowRam = ElasticHardwareProbe.isLowRamDevice(ctx)
        val tier = ElasticHardwareProbe.classifyTier(totalMb, lowRam)
        ModuleRegistry.setModuleState(0x0D, enable = true, exposeTermux = true) // power
        if (tier != ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO) {
            // Dynamic sensors get ids from 0x20 upward, so pick them by key instead of the
            // old fixed ids 0x04/0x07 (those modules no longer exist).
            val sensors = ModuleRegistry.all().filter { it.category == "Sensor" }
            fun enableFirst(vararg hints: String): Boolean {
                val m = sensors.firstOrNull { s -> hints.any { s.key.contains(it, ignoreCase = true) } }
                    ?: return false
                return ModuleRegistry.setModuleState(m.id, enable = true, exposeTermux = true) == 0
            }
            val acc = enableFirst("_acc", "accelerometer")
            val mag = enableFirst("_mag", "magnet")
            val baro = enableFirst("press", "baro")
            OhlLog.i("svc", "defaults: accel=$acc magnet=$mag barometer=$baro")
        }
        OhlLog.i("svc", "defaults applied for ${tier.name}: ${ModuleRegistry.enabledCount()} on")
    }

    private fun startServer() {
        acceptThread = Thread({
            try {
                val s = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
                s.reuseAddress = true
                server = s
                OhlLog.i("svc", "listening on 127.0.0.1:$PORT")
                notifyStatus("Active • 127.0.0.1:$PORT • ${ModuleRegistry.enabledCount()} modules")
                while (alive.get()) {
                    val client = try { s.accept() } catch (t: Throwable) { break }
                    ioPool.execute { handleClient(client) }
                }
            } catch (t: Throwable) {
                startError = t.message
                OhlLog.i("svc", "socket error: ${t.message}")
                notifyStatus("Socket error: ${t.message}")
                running = false
            }
        }, "ohl-accept").apply { isDaemon = true }
        acceptThread?.start()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.tcpNoDelay = true
            s.soTimeout = 0
            val ic = s.inetAddress
            if (!ic.isLoopbackAddress) {
                OhlLog.i("svc", "rejected non-loopback ${ic.hostAddress}")
                return
            }
            lastClient = "${ic.hostAddress}:${s.port}"
            val input: InputStream = s.getInputStream()
            val output: OutputStream = s.getOutputStream()
            val hdr = ByteArray(Protocol.HEADER_REQ)
            var authed = false
            var clientLabel = "unknown client"
            val clientIp = ic.hostAddress ?: "127.0.0.1"
            val token = TokenStore.token(applicationContext)
            while (alive.get()) {
                if (!readFully(input, hdr, hdr.size)) break
                if (String(hdr, 0, 4, Charsets.US_ASCII) != Protocol.MAGIC) {
                    writeResponse(output, Protocol.ST_BAD_REQUEST, 0, 0, "bad magic".toByteArray())
                    break
                }
                val ver = hdr[4]
                val op = hdr[5]
                val modId = hdr[6]
                val flags = hdr[7].toInt() and 0xFF
                val len = Protocol.leInt(hdr, 8)
                if (ver != Protocol.VERSION) {
                    writeResponse(output, Protocol.ST_BAD_REQUEST, modId, flags, "bad protocol version (daemon=${Protocol.VERSION}, client=$ver)".toByteArray())
                    break
                }
                if (len < 0 || len > Protocol.MAX_PAYLOAD) {
                    writeResponse(output, Protocol.ST_TOO_LARGE, modId, flags, "payload too large".toByteArray())
                    break
                }
                val payload = if (len > 0) {
                    val b = ByteArray(len)
                    if (!readFully(input, b, len)) break
                    b
                } else ByteArray(0)

                if (!authed) {
                    if (op != Protocol.OP_HELLO) {
                        writeResponse(output, Protocol.ST_DENIED, modId, flags, "HELLO required (send token)".toByteArray())
                        break
                    }
                    // HELLO is "token" or "token\nlabel". The label is self-declared, so it is
                    // only ever shown to the user in the consent prompt, never trusted for auth.
                    val hello = String(payload, Charsets.UTF_8).trim()
                    val nl = hello.indexOf('\n')
                    val sent = (if (nl >= 0) hello.substring(0, nl) else hello).trim()
                    if (nl >= 0) {
                        clientLabel = hello.substring(nl + 1).trim()
                            .replace(Regex("[\\r\\n\\t]"), " ")
                            .take(48)
                            .ifBlank { "unknown client" }
                    }
                    if (sent != token) {
                        OhlLog.i("svc", "auth failed from $lastClient")
                        writeResponse(output, Protocol.ST_DENIED, modId, flags, "bad token".toByteArray())
                        break
                    }
                    authed = true
                    OhlLog.i("svc", "client authenticated: $lastClient")
                    writeResponse(output, Protocol.ST_OK, modId, flags, "OK".toByteArray())
                    continue
                }

                if (needsConsent(op, payload)) {
                    val decision = AccessControl.guard(
                        applicationContext, clientLabel, clientIp,
                        actionSummary(op, modId, flags, payload)
                    )
                    if (decision != AccessControl.Decision.ALLOWED) {
                        val why = when (decision) {
                            AccessControl.Decision.NO_NOTIFICATIONS ->
                                "approval needs notifications: enable them for OHL, or set ACCESS CONTROL to ALLOW"
                            AccessControl.Decision.TIMEOUT -> "no answer to the access request in time"
                            else -> AccessControl.denialReason() ?: "declined"
                        }
                        OhlLog.i("access", "denied $clientLabel ($clientIp): $why")
                        writeResponse(output, Protocol.ST_DENIED, modId, flags, "access denied: $why".toByteArray())
                        continue
                    }
                    OhlLog.i("access", "allowed $clientLabel ($clientIp): ${actionSummary(op, modId, flags, payload)}")
                }

                if (op == Protocol.OP_SUBSCRIBE) {
                    if (!streamModule(input, output, modId, payload)) break
                    continue
                }

                val (status, resp) = dispatch(op, modId, flags, payload)
                writeResponse(output, status, modId, flags, resp)
                requestsServed.incrementAndGet()
            }
        }
    }

    /**
     * Serve an OP_SUBSCRIBE connection: push one snapshot frame per period until the client
     * sends OP_UNSUBSCRIBE, closes the socket, or the module is disabled / the daemon panics.
     *
     * Runs on the connection's own thread, so push frames can never interleave with replies
     * from other requests. Returns true when the connection should go back to request/response
     * mode, false when it should be closed.
     */
    private fun streamModule(
        input: InputStream,
        output: OutputStream,
        modId: Byte,
        payload: ByteArray,
    ): Boolean {
        var module = ModuleRegistry.get(modId) ?: run {
            writeResponse(output, Protocol.ST_NOT_FOUND, modId, 0, "unknown module".toByteArray())
            return true
        }
        if (!module.isEnabled) {
            writeResponse(output, Protocol.ST_NOT_ENABLED, modId, 0, "module disabled".toByteArray())
            return true
        }
        if (!module.isTermuxExposed) {
            writeResponse(output, Protocol.ST_DENIED, modId, 0, "not exposed to termux".toByteArray())
            return true
        }

        var rate = if (payload.size >= 4) Protocol.leInt(payload, 0) else 0
        if (rate <= 0) rate = if (module.sampleRateHz > 0) module.sampleRateHz else 10
        rate = rate.coerceIn(1, 500)
        var periodNs = 1_000_000_000L / rate

        fun ack(m: HardwareModule, hz: Int): ByteArray = JSONObject()
            .put("key", m.key)
            .put("rateHz", hz)
            .put("stream", true)
            .toString().toByteArray(Charsets.UTF_8)

        writeResponse(output, Protocol.ST_OK, modId, 0, ack(module, rate))
        OhlLog.i("svc", "stream start: ${module.key} @ ${rate}Hz")
        activeStreams.incrementAndGet()
        var next = System.nanoTime()
        var firstFrame = true
        try {
            while (running) {
                // Control frames arriving mid-stream (unsubscribe / re-subscribe / ping).
                if (input.available() > 0) {
                    val hdr = ByteArray(Protocol.HEADER_REQ)
                    if (!readFully(input, hdr, hdr.size)) return false
                    if (String(hdr, 0, 4, Charsets.US_ASCII) != Protocol.MAGIC) return false
                    val op = hdr[5]
                    val mid = hdr[6]
                    val len = Protocol.leInt(hdr, 8)
                    if (len < 0 || len > Protocol.MAX_PAYLOAD) return false
                    val body = if (len > 0) {
                        ByteArray(len).also { if (!readFully(input, it, len)) return false }
                    } else ByteArray(0)
                    when (op) {
                        Protocol.OP_UNSUBSCRIBE -> {
                            writeResponse(output, Protocol.ST_OK, modId, 0, "UNSUBSCRIBED".toByteArray())
                            OhlLog.i("svc", "stream stop: ${module.key}")
                            return true
                        }
                        Protocol.OP_SUBSCRIBE -> {
                            val nextMod = ModuleRegistry.get(mid)
                            if (nextMod == null) {
                                writeResponse(output, Protocol.ST_NOT_FOUND, mid, 0, "unknown module".toByteArray())
                                return true
                            }
                            if (!nextMod.isEnabled || !nextMod.isTermuxExposed) {
                                writeResponse(output, Protocol.ST_DENIED, mid, 0, "module not available".toByteArray())
                                return true
                            }
                            var hz = if (body.size >= 4) Protocol.leInt(body, 0) else 0
                            if (hz <= 0) hz = if (nextMod.sampleRateHz > 0) nextMod.sampleRateHz else 10
                            hz = hz.coerceIn(1, 500)
                            module = nextMod
                            rate = hz
                            periodNs = 1_000_000_000L / hz
                            next = System.nanoTime()
                            firstFrame = true
                            writeResponse(output, Protocol.ST_OK, mid, 0, ack(module, hz))
                            OhlLog.i("svc", "stream retarget: ${module.key} @ ${hz}Hz")
                        }
                        Protocol.OP_PING ->
                            writeResponse(output, Protocol.ST_OK, 0, 0, "PONG".toByteArray())
                        Protocol.OP_DONT_PANIC -> {
                            DontPanicController.triggerDontPanic()
                            notifyStatus("DON'T PANIC: halted")
                            writeResponse(output, Protocol.ST_PANICKED, modId, 0, "HALTED".toByteArray())
                            return true
                        }
                        else ->
                            writeResponse(output, Protocol.ST_BAD_REQUEST, mid, 0,
                                "only SUBSCRIBE/UNSUBSCRIBE/PING while streaming".toByteArray())
                    }
                }

                val now = System.nanoTime()
                if (now < next) {
                    val waitMs = (next - now) / 1_000_000L
                    if (waitMs > 0) runCatching { Thread.sleep(minOf(waitMs, 20L)) }
                    continue
                }
                if (!running || DontPanicController.isPanicked.get() || !module.isEnabled) {
                    writeResponse(output, Protocol.ST_NOT_ENABLED, modId, Protocol.FLAG_PUSH,
                        "stream stopped".toByteArray())
                    return true
                }
                val values = if (firstFrame) {
                    firstFrame = false
                    module.snapshotBlocking(600)
                } else {
                    module.snapshot()
                }
                val frame = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (f in values) frame.putFloat(f)
                writeResponse(output, Protocol.ST_OK, modId, Protocol.FLAG_PUSH, frame.array())
                next += periodNs
                // After a stall do not burst a backlog of frames to catch up.
                val behind = System.nanoTime() - next
                if (behind > 250_000_000L) next = System.nanoTime()
            }
        } catch (t: Throwable) {
            OhlLog.i("svc", "stream ended: ${t.message}")
            return false
        } finally {
            activeStreams.decrementAndGet()
        }
        return false
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = try { input.read(buf, read, len - read) } catch (_: Throwable) { -1 }
            if (n <= 0) return false
            read += n
        }
        return true
    }

    private fun writeResponse(out: OutputStream, status: Byte, modId: Byte, flags: Int, payload: ByteArray) {
        val hdr = ByteArray(Protocol.HEADER_RESP)
        System.arraycopy(Protocol.MAGIC.toByteArray(Charsets.US_ASCII), 0, hdr, 0, 4)
        hdr[4] = Protocol.VERSION
        hdr[5] = status
        hdr[6] = modId
        hdr[7] = (flags and 0xFF).toByte()
        Protocol.putLeLong(hdr, 8, ModuleRegistry.monotonicNanos())
        Protocol.putLeInt(hdr, 16, payload.size)
        out.write(hdr)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    /**
     * Which requests need the user's blessing. Reads of the module list / daemon info are
     * silent; anything that changes hardware, exports files, or streams sensor data asks once
     * per client per 15 minutes (or forever, if the user taps ALWAYS).
     */
    private fun needsConsent(op: Byte, payload: ByteArray): Boolean = when (op) {
        Protocol.OP_PING,
        Protocol.OP_INFO,
        Protocol.OP_LIST,
        Protocol.OP_LOGS,
        Protocol.OP_SCAN,
        Protocol.OP_HELLO -> false
        // Update checks are read-only; switching channel is not.
        Protocol.OP_UPDATE -> !String(payload, Charsets.UTF_8).trim().lowercase().let {
            it.isEmpty() || it == "check" || it.startsWith("check ")
        }
        // Reading the policy back is what a denied client needs to do to explain itself.
        Protocol.OP_ACCESS -> !String(payload, Charsets.UTF_8).trim().lowercase().let {
            it.isEmpty() || it == "status"
        }
        else -> true
    }

    /** Human sentence shown in the notification: what exactly is being asked for. */
    private fun actionSummary(op: Byte, modId: Byte, flags: Int, payload: ByteArray): String {
        val name = ModuleRegistry.get(modId)?.displayName
            ?: if (modId.toInt() == 0) "the daemon" else "module 0x%02X".format(modId)
        return when (op) {
            Protocol.OP_TOGGLE -> {
                val on = (flags and Protocol.FLAG_ENABLE) != 0
                "turn $name ${if (on) "on" else "off"}"
            }
            Protocol.OP_SUBSCRIBE -> "stream live data from $name"
            Protocol.OP_SNAPSHOT, Protocol.OP_SNAPSHOT_ALL -> "read sensor values ($name)"
            Protocol.OP_EXEC -> "run a command on $name"
            Protocol.OP_FILE -> "read a file from the app (${payload.size} bytes request)"
            Protocol.OP_FILES -> "list app output files"
            Protocol.OP_DEFAULTS -> "apply the default module loadout"
            Protocol.OP_DONT_PANIC -> "halt every module (DON'T PANIC)"
            Protocol.OP_UPDATE -> "change the update channel: ${String(payload, Charsets.UTF_8).trim()}"
            Protocol.OP_ACCESS -> "change the access policy: ${String(payload, Charsets.UTF_8).trim()}"
            Protocol.OP_DOCTOR -> "run self-diagnostics (doctor)"
            Protocol.OP_RELAY_FORWARD -> "relay OHWL frame to a mesh peer"
            Protocol.OP_SENSOR_QUERY -> "read live sensor snapshot"
            else -> "run operation 0x%02X on $name".format(op)
        }
    }

    private fun dispatch(op: Byte, modId: Byte, flags: Int, payload: ByteArray): Pair<Byte, ByteArray> {
        return try {
            when (op) {
                Protocol.OP_PING -> Protocol.ST_OK to "PONG".toByteArray()
                Protocol.OP_LOGS -> {
                    val n = payload.firstOrNull()?.toInt() ?: 100
                    val lines = OhlLog.snapshot().takeLast(n.coerceIn(1, 400))
                    Protocol.ST_OK to lines.joinToString("\n").toByteArray(Charsets.UTF_8)
                }
                Protocol.OP_UNSUBSCRIBE -> Protocol.ST_OK to "no active stream".toByteArray()
                Protocol.OP_DONT_PANIC -> {
                    DontPanicController.triggerDontPanic()
                    notifyStatus("DON'T PANIC: halted")
                    Protocol.ST_OK to "HALTED".toByteArray()
                }
                Protocol.OP_DOCTOR -> {
                    // Read-only self-diagnostics; always queryable, opt-in exposure via Termux flag.
                    val m = ModuleRegistry.get(Protocol.OP_DOCTOR.toByte()) ?: return Protocol.ST_NOT_FOUND to ByteArray(0)
                    if (!m.isTermuxExposed) return Protocol.ST_DENIED to ByteArray(0)
                    Protocol.ST_OK to m.execute(payload)
                }
                Protocol.OP_SCAN -> Protocol.ST_OK to ElasticHardwareProbe.scan(applicationContext).toString().toByteArray()
                Protocol.OP_INFO -> {
                    val o = JSONObject()
                    o.put("name", "Open Hardware Lab")
                    o.put("version", com.openhwlab.BuildConfig.VERSION_NAME)
                    o.put("protocol", Protocol.VERSION.toInt())
                    o.put("port", server?.localPort ?: -1)
                    o.put("running", running)
                    o.put("panicked", DontPanicController.isPanicked.get())
                    o.put("enabledCount", ModuleRegistry.enabledCount())
                    o.put("moduleCount", ModuleRegistry.all().size)
                    o.put("requestsServed", requestsServed.get())
                    o.put("streams", activeStreams.get())
                    o.put("startError", startError ?: JSONObject.NULL)
                    o.put("thermal", ThermalStatusName.get(applicationContext))
                    o.put("accessMode", AccessControl.mode(applicationContext))
                    o.put("accessPending", AccessControl.pendingCount())
                    Protocol.ST_OK to o.toString().toByteArray(Charsets.UTF_8)
                }
                Protocol.OP_UPDATE -> {
                    val cmd = String(payload, Charsets.UTF_8).trim()
                    val parts = cmd.split(Regex("\\s+"), limit = 2)
                    val verb = parts.firstOrNull()?.lowercase().orEmpty()
                    val arg = parts.getOrNull(1)?.trim()?.lowercase().orEmpty()
                    val o = JSONObject()
                    when (verb) {
                        "", "channel" -> {
                            if (arg == "beta" || arg == "stable") UpdateManager.setChannel(applicationContext, arg)
                            o.put("channel", UpdateManager.channel(applicationContext))
                            o.put("version", com.openhwlab.BuildConfig.VERSION_NAME)
                            o.put("note", "install requires the user in the app")
                        }
                        "check" -> {
                            val ch = if (arg == "beta" || arg == "stable") arg
                                     else UpdateManager.channel(applicationContext)
                            val latest = UpdateManager.latest(applicationContext, ch)
                            o.put("channel", ch)
                            o.put("installed", com.openhwlab.BuildConfig.VERSION_NAME)
                            if (latest == null) {
                                o.put("reachable", false)
                            } else {
                                o.put("reachable", true)
                                o.put("tag", latest.tag)
                                o.put("version", latest.versionName)
                                o.put("prerelease", latest.prerelease)
                                o.put("asset", latest.assetName)
                                o.put("size", latest.assetSize)
                                o.put("newer", latest.isNewerThanThisApp)
                            }
                        }
                        else -> {
                            o.put("error", "unknown update command")
                            o.put("usage", "update [check [beta|stable] | channel [beta|stable]]")
                        }
                    }
                    Protocol.ST_OK to o.toString().toByteArray(Charsets.UTF_8)
                }
                Protocol.OP_DEFAULTS -> {
                    applyDefaultLoadout()
                    notifyStatus("Active • ${ModuleRegistry.enabledCount()} modules on")
                    Protocol.ST_OK to JSONObject()
                        .put("applied", true)
                        .put("enabledCount", ModuleRegistry.enabledCount())
                        .put("enabled", JSONArray(ModuleRegistry.all().filter { it.isEnabled }.map { it.key }))
                        .toString().toByteArray()
                }
                Protocol.OP_LIST -> {
                    val arr = JSONArray()
                    for (m in ModuleRegistry.all()) {
                        val o = JSONObject()
                        o.put("id", m.id.toInt() and 0xFF)
                        o.put("key", m.key)
                        o.put("name", m.displayName)
                        o.put("category", m.category)
                        o.put("description", m.description)
                        o.put("enabled", m.isEnabled)
                        o.put("exposed", m.isTermuxExposed)
                        o.put("supported", m.isSupported(applicationContext))
                        o.put("minTier", m.minTier.name)
                        o.put("rateHz", m.sampleRateHz)
                        o.put("permission", m.requiresPermission ?: JSONObject.NULL)
                        o.put("lastError", m.lastError ?: JSONObject.NULL)
                        arr.put(o)
                    }
                    val root = JSONObject()
                    root.put("modules", arr)
                    root.put("panicked", DontPanicController.isPanicked.get())
                    root.put("enabledCount", ModuleRegistry.enabledCount())
                    root.put("requestsServed", requestsServed.get())
                    Protocol.ST_OK to root.toString().toByteArray(Charsets.UTF_8)
                }
                Protocol.OP_ACCESS -> {
                    val cmd = String(payload, Charsets.UTF_8).trim()
                    val parts = cmd.split(Regex("\\s+"), limit = 2)
                    val verb = parts.firstOrNull()?.lowercase().orEmpty()
                    val arg = parts.getOrNull(1)?.trim().orEmpty()
                    when (verb) {
                        "", "status" -> Protocol.ST_OK to AccessControl.statusJson(applicationContext).toString().toByteArray(Charsets.UTF_8)
                        "mode" -> {
                            AccessControl.setMode(applicationContext, arg.lowercase())
                            notifyStatus("Access mode: ${AccessControl.mode(applicationContext)}")
                            Protocol.ST_OK to AccessControl.statusJson(applicationContext).toString().toByteArray(Charsets.UTF_8)
                        }
                        "allow", "deny" -> {
                            if (arg.isEmpty()) return Protocol.ST_BAD_REQUEST to "usage: access $verb <client label>".toByteArray()
                            AccessControl.setRule(applicationContext, arg, verb == "allow")
                            Protocol.ST_OK to AccessControl.statusJson(applicationContext).toString().toByteArray(Charsets.UTF_8)
                        }
                        "clear" -> {
                            if (arg.isEmpty()) AccessControl.clearAll(applicationContext)
                            else AccessControl.clearRule(applicationContext, arg)
                            Protocol.ST_OK to AccessControl.statusJson(applicationContext).toString().toByteArray(Charsets.UTF_8)
                        }
                        else -> Protocol.ST_BAD_REQUEST to
                            "usage: access [status | mode ask|allow|deny | allow|deny|clear <label> | clear]".toByteArray()
                    }
                }
                Protocol.OP_TOGGLE -> {
                    if (DontPanicController.isPanicked.get() && (flags and Protocol.FLAG_ENABLE) != 0) {
                        return Protocol.ST_PANICKED to "panicked; reset first".toByteArray()
                    }
                    val enable = (flags and Protocol.FLAG_ENABLE) != 0
                    val expose = if ((flags and Protocol.FLAG_EXPOSE_SET) != 0) ((flags and Protocol.FLAG_EXPOSE_TERMUX) != 0) else null
                    when (ModuleRegistry.setModuleState(modId, enable, expose)) {
                        0 -> {
                            notifyStatus("Active • ${ModuleRegistry.enabledCount()} modules on")
                            Protocol.ST_OK to "OK".toByteArray()
                        }
                        -1 -> Protocol.ST_NOT_FOUND to "unknown module".toByteArray()
                        -2 -> Protocol.ST_PANICKED to "panicked".toByteArray()
                        -4 -> Protocol.ST_NOT_FOUND to "not supported on this device".toByteArray()
                        -5 -> Protocol.ST_INTERNAL to "start failed: ${ModuleRegistry.get(modId)?.lastError}".toByteArray()
                        else -> Protocol.ST_INTERNAL to "toggle failed".toByteArray()
                    }
                }
                Protocol.OP_SNAPSHOT -> {
                    val m = ModuleRegistry.get(modId) ?: return Protocol.ST_NOT_FOUND to ByteArray(0)
                    if (!m.isEnabled) return Protocol.ST_NOT_ENABLED to ByteArray(0)
                    if (!m.isTermuxExposed) return Protocol.ST_DENIED to ByteArray(0)
                    val v = m.snapshotBlocking(600)
                    val buf = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                    for (f in v) buf.putFloat(f)
                    Protocol.ST_OK to buf.array()
                }
                Protocol.OP_SNAPSHOT_ALL -> {
                    val arr = JSONArray()
                    for (m in ModuleRegistry.all()) {
                        if (!m.isEnabled) continue
                        val o = JSONObject()
                        o.put("id", m.id.toInt() and 0xFF)
                        o.put("key", m.key)
                        o.put("name", m.displayName)
                        val va = JSONArray()
                        for (f in m.snapshot()) va.put(f.toDouble())
                        o.put("values", va)
                        arr.put(o)
                    }
                    val root = JSONObject()
                    root.put("tsNs", ModuleRegistry.monotonicNanos())
                    root.put("panicked", DontPanicController.isPanicked.get())
                    root.put("snapshots", arr)
                    Protocol.ST_OK to root.toString().toByteArray(Charsets.UTF_8)
                }
                Protocol.OP_FILE -> {
                    val off = if (payload.size >= 4) Protocol.leInt(payload, 0) else 0
                    val pathStart = if (payload.size >= 4) 4 else 0
                    val path = String(payload, pathStart, payload.size - pathStart, Charsets.UTF_8)
                    val f = FileIo.resolveReadable(applicationContext, path)
                        ?: return Protocol.ST_DENIED to "path outside app files".toByteArray()
                    if (!f.isFile) return Protocol.ST_NOT_FOUND to ByteArray(0)
                    val total = f.length()
                    if (off < 0 || off.toLong() > total) {
                        return Protocol.ST_BAD_REQUEST to "offset out of range".toByteArray()
                    }
                    val chunk = minOf((Protocol.MAX_PAYLOAD - 4).toLong(), total - off).toInt()
                    val out = ByteArray(4 + chunk)
                    Protocol.putLeInt(out, 0, if (total > Int.MAX_VALUE) Int.MAX_VALUE else total.toInt())
                    java.io.RandomAccessFile(f, "r").use { raf ->
                        raf.seek(off.toLong())
                        raf.readFully(out, 4, chunk)
                    }
                    Protocol.ST_OK to out
                }
                Protocol.OP_FILES -> {
                    val root = FileIo.outDir(applicationContext)
                    val sub = String(payload, Charsets.UTF_8).trim()
                    val dir = if (sub.isEmpty()) root else File(root, sub)
                    val rootPath = runCatching { root.canonicalPath }.getOrDefault(root.path)
                    val target = runCatching { dir.canonicalFile }.getOrNull()
                    if (target == null ||
                        !(target.path == rootPath || target.path.startsWith(rootPath + File.separator))
                    ) {
                        Protocol.ST_DENIED to "outside output dir".toByteArray()
                    } else {
                        val body = target.listFiles()
                            ?.sortedByDescending { it.lastModified() }
                            ?.joinToString("\n") {
                                if (it.isDirectory) "${it.name}/\t0\t${it.absolutePath}"
                                else "${it.name}\t${it.length()}\t${it.absolutePath}"
                            }
                            ?: ""
                        Protocol.ST_OK to body.toByteArray(Charsets.UTF_8)
                    }
                }
                Protocol.OP_EXEC -> {
                    val m = ModuleRegistry.get(modId) ?: return Protocol.ST_NOT_FOUND to ByteArray(0)
                    if (!m.isEnabled) return Protocol.ST_NOT_ENABLED to ByteArray(0)
                    if (!m.isTermuxExposed) return Protocol.ST_DENIED to ByteArray(0)
                    Protocol.ST_OK to m.execute(payload)
                }
                Protocol.OP_COMPUTE_OFFLOAD -> {
                    // Peer asked us to run a module locally. Opt-in only.
                    if (!MeshLabManager.allowRemoteCompute(applicationContext)) {
                        return Protocol.ST_DENIED to "remote compute disabled".toByteArray()
                    }
                    if (payload.size < 2) return Protocol.ST_BAD_REQUEST to ByteArray(0)
                    val modId = (payload[0].toInt() and 0xFF).toByte()
                    val args = payload.copyOfRange(1, payload.size)
                    val m = ModuleRegistry.get(modId) ?: return Protocol.ST_NOT_FOUND to ByteArray(0)
                    if (!m.isEnabled) return Protocol.ST_NOT_ENABLED to ByteArray(0)
                    Protocol.ST_OK to m.execute(args)
                }
                Protocol.OP_RELAY_FORWARD -> {
                    // Relay forward: payload = targetDeviceId + NUL + targetPayload.
                    // Forward to target peer via OP_EXEC and return target's response.
                    if (!MeshLabManager.allowRemoteCompute(applicationContext)) {
                        return Protocol.ST_DENIED to "remote compute disabled".toByteArray()
                    }
                    val nulIdx = payload.indexOfFirst { it == 0.toByte() }
                    if (nulIdx < 0) return Protocol.ST_BAD_REQUEST to ByteArray(0)
                    val targetId = String(payload.copyOfRange(0, nulIdx), Charsets.UTF_8)
                    val targetPayload = payload.copyOfRange(nulIdx + 1, payload.size)
                    val modId = (payload[0].toInt() and 0xFF).toByte()
                    val target = MeshLabManager.peers().firstOrNull { it.deviceId == targetId } ?: return Protocol.ST_NOT_FOUND to ByteArray(0)
                    Protocol.ST_OK to MeshLabManager.computeOffload(target, modId.toInt(), targetPayload)
                }
                Protocol.OP_SENSOR_QUERY -> {
                    // Peer asked for a live sensor snapshot. Opt-in only.
                    if (!MeshLabManager.allowRemoteSensors(applicationContext)) {
                        return Protocol.ST_DENIED to "remote sensors disabled".toByteArray()
                    }
                    if (payload.size < 1) return Protocol.ST_BAD_REQUEST to ByteArray(0)
                    val sensorId = (payload[0].toInt() and 0xFF).toByte()
                    val rateHz = if (payload.size >= 5) {
                        (payload[1].toInt() and 0xFF) or
                            ((payload[2].toInt() and 0xFF) shl 8) or
                            ((payload[3].toInt() and 0xFF) shl 16) or
                            ((payload[4].toInt() and 0xFF) shl 24)
                    } else 0
                    val m = ModuleRegistry.get(sensorId) ?: return Protocol.ST_NOT_FOUND to ByteArray(0)
                    if (!m.isEnabled) return Protocol.ST_NOT_ENABLED to ByteArray(0)
                    if (!m.isTermuxExposed) return Protocol.ST_DENIED to ByteArray(0)
                    val snapshot = m.snapshot()
                    val arr = JSONArray()
                    for (f in snapshot) arr.put(f.toDouble())
                    Protocol.ST_OK to JSONObject()
                        .put("sensorId", sensorId.toInt())
                        .put("rateHz", rateHz)
                        .put("values", arr)
                        .put("tsNs", System.currentTimeMillis() * 1_000_000L)
                        .toString().toByteArray(Charsets.UTF_8)
                }
                else -> Protocol.ST_BAD_REQUEST to "unknown op".toByteArray()
            }
        } catch (t: Throwable) {
            OhlLog.i("svc", "dispatch error: ${t.message}")
            Protocol.ST_INTERNAL to ((t.message ?: "error").toByteArray())
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(CHANNEL_ID, "Open Hardware Lab", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Hardware instrumentation daemon status"
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val panicIntent = Intent(this, OpenHwLabService::class.java).apply { action = ACTION_PANIC }
        val resetIntent = Intent(this, OpenHwLabService::class.java).apply { action = ACTION_RESET_PANIC }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        val panicPi = PendingIntent.getService(this, 1, panicIntent, flags)
        val resetPi = PendingIntent.getService(this, 2, resetIntent, flags)
        val uiIntent = Intent(this, com.openhwlab.ui.MainActivity::class.java)
        val uiPi = PendingIntent.getActivity(this, 3, uiIntent, flags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        builder.setContentTitle("Open Hardware Lab")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(uiPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "DON'T PANIC", panicPi).build())
            .addAction(Notification.Action.Builder(null, "RESET", resetPi).build())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun notifyStatus(text: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }

    /**
     * Android 14+ blocks camera and microphone use from a background foreground-service
     * unless the service type mask includes CAMERA / MICROPHONE (and the runtime permission
     * is granted). Without this the HAL opens normally but delivers no frames and the mic
     * returns pure digital silence.
     */
    private fun startForegroundCompat(n: Notification) {
        val sdk = Build.VERSION.SDK_INT
        if (sdk < 29) {
            @Suppress("DEPRECATION")
            startForeground(NOTIF_ID, n)
            return
        }
        var mask = 0
        if (sdk >= 34) mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (sdk >= 30) {
            if (hasPerm(android.Manifest.permission.CAMERA)) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (hasPerm(android.Manifest.permission.RECORD_AUDIO)) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        // Try the richest mask, then specialUse only, then the plain (manifest) form.
        val candidates = LinkedHashSet<Int>()
        candidates.add(mask)
        if (sdk >= 34) candidates.add(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        for (m in candidates) {
            try {
                if (m == 0) {
                    @Suppress("DEPRECATION")
                    startForeground(NOTIF_ID, n)
                } else {
                    startForeground(NOTIF_ID, n, m)
                }
                OhlLog.i("svc", "foreground types=0x${Integer.toHexString(m)}")
                return
            } catch (t: Throwable) {
                OhlLog.i("svc", "startForeground mask=0x${Integer.toHexString(m)} rejected: ${t.javaClass.simpleName}")
            }
        }
        @Suppress("DEPRECATION")
        runCatching { startForeground(NOTIF_ID, n) }
            .onFailure { OhlLog.i("svc", "foreground start failed: ${it.message}") }
    }

    private fun hasPerm(p: String): Boolean =
        checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun shutdownService() {
        alive.set(false)
        running = false
        ModuleRegistry.disableAllImmediate()
        runCatching { server?.close() }
        server = null
        OhlLog.i("svc", "shutdown")
        ioPool.shutdownNow()
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        AccessControl.cancelPending()
        shutdownService()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

object ThermalStatusName {
    fun get(ctx: Context): String {
        if (Build.VERSION.SDK_INT < 29) return "n/a"
        val status = runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE)
            val m = am.javaClass.getMethod("getCurrentThermalStatus")
            m.invoke(am) as Int
        }.getOrNull() ?: return "n/a"
        return when (status) {
            0 -> "none"; 1 -> "light"; 2 -> "moderate"; 3 -> "severe"
            4 -> "critical"; 5 -> "emergency"; 6 -> "shutdown"; else -> "n/a"
        }
    }
}
