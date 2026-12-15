package com.openhwlab.core

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import com.openhwlab.BuildConfig
import com.openhwlab.core.Protocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Mesh Labs — professional mesh network module for Ptilo — Open Hardware Lab.
 *
 * Turns Ptilo into a peer of a local mesh: each instance broadcasts a JSON presence
 * beacon on UDP, listens for beacons from other Ptilo instances, and keeps a table of
 * reachable peers plus the "lab rooms" they belong to. Peers can speak OHWL v2 to each
 * other over plain TCP (the same 47820 loopback protocol, just aimed at a remote host).
 *
 * Resource pooling (swarm architecture):
 *   - Each peer advertises its available resources in its beacon: sensors, compute
 *     modules, NPU packs, storage, relay capability.
 *   - Any peer in a shared room can query another peer's live sensor data.
 *   - Compute offload (opt-in, default off): run a module on a capable peer.
 *   - Peers are scored by advertised modules + shared room + recency; latency breaks ties.
 *   - Jobs are queued and retried on alternate peers if the first choice fails.
 *   - Recent results are cached keyed by (module, payload hash).
 *
 * Nothing here sends data to Ptilo's servers (there are none). All traffic stays on the
 * local network unless the user manually adds a remote peer. All sharing is opt-in.
 */
object MeshLabManager {

    private const val TAG = "meshlab"
    private const val BEACON_PORT = 47821
    private const val OHWL_PORT = 47820
    private const val BEACON_INTERVAL_MS = 5000L
    private const val PEER_STALE_MS = 30000L
    private const val PING_TIMEOUT_MS = 3000L
    private const val RESULT_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val MAX_OFFLOAD_RETRIES = 2
    private const val PREFS = "ohl_prefs"
    private const val KEY_ALLOW_REMOTE_COMPUTE = "mesh_allow_remote_compute"
    private const val KEY_ALLOW_REMOTE_SENSORS = "mesh_allow_remote_sensors"
    private const val KEY_PREFER_LOCAL_ONLY = "mesh_prefer_local_only"
    private const val KEY_RELAY_MODE = "mesh_relay_mode"
    private const val RELAY_PORT = 47822

    /** This device's stable mesh id (16 hex chars), regenerated on app data clear. */
    val deviceId: String by lazy {
        val ctx = AppCtx.get() ?: return@lazy "unknown"
        val prefs = ctx.getSharedPreferences("ohl_prefs", Context.MODE_PRIVATE)
        prefs.getString("mesh_device_id", null)?.let { return@let it }
        val ba = ByteArray(8)
        Random.nextBytes(ba)
        val id = ba.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("mesh_device_id", id).apply()
        id
    }

    /** Human-readable name shown to peers. */
    var deviceName: String = Build.MODEL.orEmpty()
        private set

    /** Opt-in: volunteer as a relay for peers that can't reach each other directly. Default off. */
    var isRelay: Boolean = false
        private set

    /** Resources this device is willing to share with the mesh. Key = resource type. */
    var sharedResources: MutableMap<String, MeshResource> = mutableMapOf()

    private val peers = ConcurrentHashMap<String, Peer>()
    private val rooms = ConcurrentHashMap<String, LabRoom>()
    private var beaconSocket: DatagramSocket? = null
    private var listenSocket: DatagramSocket? = null
    private var relayServerSocket: ServerSocket? = null
    private var relayServerThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var running = false
    private val io = Executors.newFixedThreadPool(8, { r -> Thread(r, "meshlab-$r") })

    /** Result cache: key = "${modId}:${payloadHash}" -> (result, ts). */
    private val resultCache = ConcurrentHashMap<String, CachedResult>()

    /** Offload job queue: (modId, payload, targetRoom, reply). */
    private val jobQueue = LinkedBlockingQueue<OffloadJob>()

    /** Sensor query cache: key = "${peerId}:${sensorId}" -> (snapshot, ts). */
    private val sensorCache = ConcurrentHashMap<String, CachedSensor>()

    /** All known peers, freshest first. */
    fun peers(): List<Peer> = peers.values.toList().sortedByDescending { it.lastSeen }

    /** Peers currently joined to [roomId]. */
    fun peersInRoom(roomId: String): List<Peer> =
        rooms[roomId]?.members?.asSequence()?.mapNotNull { peers[it] }?.toList() ?: emptyList()

    /** Rooms this device has joined. */
    fun myRooms(): List<String> = rooms.keys.toList()

    /** Opt-in: may this device run jobs offloaded by mesh peers? Default off. */
    fun allowRemoteCompute(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_REMOTE_COMPUTE, false)

    fun setAllowRemoteCompute(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ALLOW_REMOTE_COMPUTE, on).apply()
        OhlLog.i(TAG, "allow remote compute = $on")
    }

    /** Opt-in: may mesh peers query this device's sensors? Default off. */
    fun allowRemoteSensors(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_REMOTE_SENSORS, false)

    fun setAllowRemoteSensors(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ALLOW_REMOTE_SENSORS, on).apply()
        OhlLog.i(TAG, "allow remote sensors = $on")
    }

    /** If true, never use an online relay — local LAN only. Default false. */
    fun preferLocalOnly(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PREFER_LOCAL_ONLY, false)

    fun setPreferLocalOnly(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PREFER_LOCAL_ONLY, on).apply()
        OhlLog.i(TAG, "prefer local only = $on")
    }

    /** Opt-in: volunteer as a relay for peers that can't reach each other directly. Default off. */
    fun isRelayMode(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_RELAY_MODE, false)

    fun setRelayMode(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_RELAY_MODE, on).apply()
        if (running) {
            if (on) startRelayServer() else stopRelayServer()
        }
        OhlLog.i(TAG, "relay mode = $on")
    }

    // ---------------------------------------------------------------- resource pooling

    /** Register a resource this device is willing to share. */
    fun shareResource(type: String, name: String, description: String, available: Boolean = true) {
        sharedResources[type] = MeshResource(type, name, description, available, System.currentTimeMillis())
        OhlLog.i(TAG, "shared resource: $type ($name)")
    }

    /** Unshare a resource. */
    fun unshareResource(type: String) {
        sharedResources.remove(type)
        OhlLog.i(TAG, "unshared resource: $type")
    }

    /** Get this device's shared resources as a JSON object for beaconing. */
    fun resourcesJson(): JSONObject {
        val arr = JSONArray()
        for ((type, res) in sharedResources) {
            arr.put(res.toJson())
        }
        return JSONObject().put("resources", arr)
    }

    /** Aggregate all resources offered by connected peers in shared rooms. */
    fun pooledResources(): List<PooledResource> {
        val now = System.currentTimeMillis()
        val pooled = mutableMapOf<String, PooledResource>()
        for (p in peers()) {
            if (now - p.lastSeen > PEER_STALE_MS) continue
            if (sharedRoom(p) == null) continue
            for ((rType, r) in p.resources) {
                val existing = pooled[rType]
                if (existing == null) {
                    pooled[rType] = PooledResource(
                        type = rType,
                        name = r.name,
                        description = r.description,
                        available = r.available,
                        providers = mutableSetOf(p.deviceId),
                        providerCount = 1,
                        lastSeen = now
                    )
                } else {
                    existing.providers.add(p.deviceId)
                    existing.providerCount = existing.providers.size
                    existing.lastSeen = now
                }
            }
        }
        return pooled.values.toList().sortedBy { it.name }
    }

    /** Resources this device offers locally. */
    fun localResources(): List<MeshResource> = sharedResources.values.toList()

    /** Called by the UI / shell to register this device in a room. */
    fun joinRoom(roomId: String, passphrase: String? = null) {
        val room = rooms.getOrPut(roomId) {
            LabRoom(roomId, passphraseHash(passphrase), mutableSetOf(), System.currentTimeMillis())
        }
        room.members.add(deviceId)
        OhlLog.i(TAG, "joined room $roomId")
    }

    fun leaveRoom(roomId: String) {
        rooms[roomId]?.members?.remove(deviceId)
        if (rooms[roomId]?.members?.isEmpty() == true) rooms.remove(roomId)
        OhlLog.i(TAG, "left room $roomId")
    }

    // ---------------------------------------------------------------- peer scoring & discovery

    /** Score a peer for offloading [moduleId]. Higher = better. */
    fun peerScore(moduleId: Int, p: Peer): Int {
        var score = 0
        if (p.modules.contains(moduleId)) score += 100
        val shared = sharedRoom(p)
        if (shared != null) score += 50
        // Recency: fresher beacons are more trustworthy.
        val age = System.currentTimeMillis() - p.lastSeen
        if (age < 10_000) score += 30 else if (age < 60_000) score += 10
        return score
    }

    /** Best capable peer in a shared room for [moduleId], scored. Includes relay peers. */
    fun findCapablePeer(moduleId: Int): Peer? {
        val now = System.currentTimeMillis()
        val candidates = peers().filter { p ->
            p.modules.contains(moduleId) && sharedRoom(p) != null &&
                now - p.lastSeen < PEER_STALE_MS
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull { peerScore(moduleId, it) }
    }

    /**
     * Best capable peer reachable via relay for [moduleId]. A relay peer advertises
     * `relay=true` in its beacon and can forward OHWL v2 frames for NAT'd peers.
     */
    fun findRelayPeer(moduleId: Int): Peer? {
        val now = System.currentTimeMillis()
        val candidates = peers().filter { p ->
            p.modules.contains(moduleId) && p.isRelay && sharedRoom(p) != null &&
                now - p.lastSeen < PEER_STALE_MS
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull { peerScore(moduleId, it) }
    }

    /** Best peer offering a specific sensor type in a shared room. */
    fun findSensorPeer(sensorType: String): Peer? {
        val now = System.currentTimeMillis()
        val candidates = peers().filter { p ->
            p.sensors.contains(sensorType) && sharedRoom(p) != null &&
                now - p.lastSeen < PEER_STALE_MS
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull {
            val age = now - it.lastSeen
            if (age < 10_000) 100 else if (age < 60_000) 50 else 10
        }
    }

    private fun sharedRoom(p: Peer): String? =
        myRooms().firstOrNull { r -> p.rooms.contains(r) }

    // ---------------------------------------------------------------- sensor sharing

    /**
     * Query a peer for a live sensor snapshot. Returns the sensor's FloatArray as
     * a JSON object, or an empty JSON object on failure.
     *
     * Opt-in: the responding device must have "allow remote sensors" enabled.
     */
    fun querySensor(peer: Peer, sensorId: Int, rateHz: Int = 0, ctx: Context): JSONObject {
        if (!ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ALLOW_REMOTE_SENSORS, false)) {
            OhlLog.i(TAG, "sensor query rejected: remote sensors disabled for ${peer.deviceId}")
            return JSONObject().put("error", "remote sensors disabled")
        }
        val payload = ByteArray(5)
        payload[0] = sensorId.toByte()
        payload[1] = (rateHz and 0xFF).toByte()
        payload[2] = ((rateHz shr 8) and 0xFF).toByte()
        payload[3] = ((rateHz shr 16) and 0xFF).toByte()
        payload[4] = ((rateHz shr 24) and 0xFF).toByte()
        val frame = Protocol.buildRequestFrame(Protocol.OP_SENSOR_QUERY, sensorId.toByte(), 0x00, payload)
        val resp = try {
            sendOhwl(peer, frame)
        } catch (e: Exception) {
            OhlLog.i(TAG, "sensor query to ${peer.deviceId} failed: ${e.message}")
            return JSONObject().put("error", e.message ?: "unknown")
        }
        return parseSensorResponse(resp)
    }

    /** Query the best available peer for a sensor type. */
    fun queryBestSensor(ctx: Context, sensorType: String, sensorId: Int, rateHz: Int = 0): JSONObject {
        if (!allowRemoteSensors(ctx)) {
            return JSONObject().put("error", "remote sensors disabled locally")
        }
        val peer = findSensorPeer(sensorType) ?: return JSONObject().put("error", "no peer offering $sensorType")
        val cacheKey = "${peer.deviceId}:$sensorId"
        val cached = sensorCache[cacheKey]
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.ts < RESULT_CACHE_TTL_MS) {
            return cached.snapshot
        }
        val result = querySensor(peer, sensorId, rateHz, ctx)
        sensorCache[cacheKey] = CachedSensor(result, now)
        return result
    }

    private fun parseSensorResponse(resp: ByteArray): JSONObject {
        return try {
            val str = String(resp, StandardCharsets.UTF_8).trim()
            if (str.isEmpty()) JSONObject().put("error", "empty response")
            else JSONObject(str)
        } catch (e: Exception) {
            JSONObject().put("error", "parse failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- compute offload

    /**
     * Offload module [modId] with [payload] to the best capable peer in a shared room,
     * with retries on alternates. Returns the peer's raw OHWL v2 response frame, or
     * an empty byte array if no capable peer responded.
     *
     * Result cache is consulted first keyed by (modId, payload sha256).
     */
    fun offloadToBestPeer(ctx: Context, modId: Int, payload: ByteArray): ByteArray {
        if (!allowRemoteCompute(ctx)) {
            OhlLog.i(TAG, "offload rejected: remote compute disabled")
            return ByteArray(0)
        }
        val cacheKey = "$modId:${sha256Hex(payload)}"
        val cached = resultCache[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.ts < RESULT_CACHE_TTL_MS) {
            OhlLog.i(TAG, "offload cache hit for module $modId")
            return cached.result
        }
        val peer = findCapablePeer(modId)
        var result = if (peer != null) computeOffload(peer, modId, payload) else ByteArray(0)
        var attempts = 1
        while (result.isEmpty() && attempts < MAX_OFFLOAD_RETRIES) {
            val alternate = peers().firstOrNull { p ->
                p.deviceId != peer?.deviceId &&
                    p.modules.contains(modId) &&
                    sharedRoom(p) != null
            } ?: break
            OhlLog.i(TAG, "offload retry ${attempts + 1} to ${alternate.deviceId}")
            result = computeOffload(alternate, modId, payload)
            attempts++
        }
        // Fall back to relay if direct peers are unreachable and local-only is off.
        if (result.isEmpty() && !preferLocalOnly(ctx)) {
            val relay = findRelayPeer(modId)
            if (relay != null) {
                OhlLog.i(TAG, "offload via relay ${relay.deviceId}")
                result = computeOffloadViaRelay(relay, modId, payload)
            }
        }
        if (result.isNotEmpty()) {
            resultCache[cacheKey] = CachedResult(result, System.currentTimeMillis())
        }
        return result
    }

    /**
     * Ping [peer] over TCP OHWL v2 (OP_PING) and return round-trip ms, or -1 if unreachable.
     */
    fun pingMs(peer: Peer): Long {
        val frame = Protocol.buildRequestFrame(Protocol.OP_PING, 0, 0x00, ByteArray(0))
        val t0 = System.currentTimeMillis()
        val resp = try {
            sendOhwl(peer, frame)
        } catch (e: Exception) {
            return -1
        }
        val t1 = System.currentTimeMillis()
        return if (resp.isNotEmpty() && resp[0] == Protocol.ST_OK) (t1 - t0) else -1
    }

    /**
     * Ask [peer] to run module [modId] with [payload] over OHWL v2, and return the peer's
     * raw response frame. Returns an empty byte array on any failure.
     */
    fun computeOffload(peer: Peer, modId: Int, payload: ByteArray): ByteArray {
        val frame = Protocol.buildRequestFrame(Protocol.OP_EXEC, modId.toInt().toByte(), 0x00, payload)
        return try {
            sendOhwl(peer, frame)
        } catch (e: Exception) {
            OhlLog.i(TAG, "offload to ${peer.deviceId} failed: ${e.message}")
            ByteArray(0)
        }
    }

    /**
     * Offload via a relay peer: send OP_RELAY_FORWARD to the relay with payload =
     * targetDeviceId + NUL byte + target payload. The relay unpacks, forwards to the
     * target via OP_EXEC, and returns the target's response.
     */
    private fun computeOffloadViaRelay(relay: Peer, targetModId: Int, targetPayload: ByteArray): ByteArray {
        val targetId = peers.values.firstOrNull { it.modules.contains(targetModId) && sharedRoom(it) != null }
            ?.deviceId ?: ""
        val relayPayload = targetId.toByteArray(Charsets.UTF_8) + byteArrayOf(0) + targetPayload
        val frame = Protocol.buildRequestFrame(Protocol.OP_RELAY_FORWARD, targetModId.toByte(), 0x00, relayPayload)
        return sendOhwl(relay, frame)
    }

    /** Clear the offload result cache. */
    fun clearResultCache() {
        resultCache.clear()
    }

    /** Clear the sensor cache. */
    fun clearSensorCache() {
        sensorCache.clear()
    }

    /** Add a peer manually (host:port) when discovery can't reach it. */
    fun addManualPeer(host: String, port: Int = OHWL_PORT, label: String? = null) {
        val id = "manual-${host.hashCode()}"
        peers[id] = Peer(id, label.orEmpty(), host, port, "", 0, emptyList(), emptyList<Int>(), "", System.currentTimeMillis(), false, emptyList(), emptyMap<String, MeshResource>())
        OhlLog.i(TAG, "manual peer $host:$port")
    }

    /** Open a TCP OHWL v2 connection to a peer. Caller closes the socket. */
    fun openSocket(deviceId: String): Socket? {
        val p = peers[deviceId] ?: return null
        return try {
            Socket(p.host, p.port).apply { soTimeout = 10000 }
        } catch (e: IOException) {
            OhlLog.i(TAG, "socket to ${p.host}:${p.port} failed: ${e.message}")
            null
        }
    }

    /** Send an OHWL v2 frame to [peer] and read the response frame. */
    fun sendOhwl(peer: Peer, frame: ByteArray): ByteArray {
        val s = openSocket(peer.deviceId) ?: return ByteArray(0)
        return try {
            java.io.DataOutputStream(s.outputStream).use { out ->
                java.io.DataInputStream(s.inputStream).use { inp ->
                    out.write(frame)
                    out.flush()
                    inp.readAllBytes()
                }
            }
        } finally {
            s.close()
        }
    }

    // ---------------------------------------------------------------- lifecycle

    fun start(ctx: Context) {
        if (running) return
        running = true
        val wifi = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifi?.createMulticastLock("meshlab")?.apply {
            setReferenceCounted(true)
            acquire()
        }
        io.execute { beaconLoop(ctx) }
        io.execute { listenLoop() }
        io.execute { jobProcessor(ctx) }
        if (isRelayMode(ctx)) startRelayServer()
        OhlLog.i(TAG, "mesh started deviceId=$deviceId")
    }

    fun stop() {
        running = false
        io.shutdownNow()
        try { multicastLock?.release() } catch (_: Exception) {}
        try { beaconSocket?.close() } catch (_: Exception) {}
        try { listenSocket?.close() } catch (_: Exception) {}
        try { relayServerSocket?.close() } catch (_: Exception) {}
        relayServerThread?.interrupt()
        multicastLock = null
        beaconSocket = null
        listenSocket = null
        relayServerSocket = null
        relayServerThread = null
        OhlLog.i(TAG, "mesh stopped")
    }

    /** Start the TCP relay server on port 47822 if relay mode is on. */
    private fun startRelayServer() {
        stopRelayServer()
        relayServerThread = Thread({
            relayServerSocket = try {
                ServerSocket(RELAY_PORT).apply { reuseAddress = true }
            } catch (e: IOException) {
                OhlLog.i(TAG, "relay server socket failed: ${e.message}")
                return@Thread
            }
            OhlLog.i(TAG, "relay server listening on $RELAY_PORT")
            while (running && !Thread.currentThread().isInterrupted) {
                try {
                    val client = relayServerSocket?.accept()
                    if (client != null) {
                        io.execute { handleRelayClient(client) }
                    }
                } catch (e: IOException) {
                    if (running) OhlLog.i(TAG, "relay accept failed: ${e.message}")
                }
            }
        })
        relayServerThread?.start()
    }

    /** Stop the relay server. */
    private fun stopRelayServer() {
        try { relayServerSocket?.close() } catch (_: Exception) {}
        relayServerThread?.interrupt()
        relayServerSocket = null
        relayServerThread = null
    }

    /**
     * Handle a relay client connection. The client sends an OHWL v2 request frame with
     * OP_RELAY_FORWARD. We unpack targetDeviceId + NUL + targetPayload, forward to the
     * target peer via OP_EXEC, and return the target's response frame.
     */
    private fun handleRelayClient(client: Socket) {
        client.soTimeout = 10000
        try {
            val header = client.inputStream.readNBytes(Protocol.HEADER_REQ)
            if (header.size < Protocol.HEADER_REQ) return
            val op = header[5].toInt() and 0xFF
            val modId = header[6].toInt() and 0xFF
            val len = ((header[8].toInt() and 0xFF) or
                ((header[9].toInt() and 0xFF) shl 8) or
                ((header[10].toInt() and 0xFF) shl 16) or
                ((header[11].toInt() and 0xFF) shl 24))
            val payload = if (len > 0) client.inputStream.readNBytes(len) else ByteArray(0)
            if (op != Protocol.OP_RELAY_FORWARD.toInt()) return
            // Parse targetDeviceId + NUL + targetPayload
            val nulIdx = payload.indexOfFirst { it == 0.toByte() }
            if (nulIdx < 0) return
            val targetId = String(payload.copyOfRange(0, nulIdx), Charsets.UTF_8)
            val targetPayload = payload.copyOfRange(nulIdx + 1, payload.size)
            val target = peers.values.firstOrNull { it.deviceId == targetId }
            val response = if (target != null) {
                computeOffload(target, modId, targetPayload)
            } else {
                ByteArray(0)
            }
            client.outputStream.use { out ->
                out.write(response)
                out.flush()
            }
        } catch (e: IOException) {
            OhlLog.i(TAG, "relay client handler error: ${e.message}")
        } finally {
            client.close()
        }
    }

    private fun jobProcessor(ctx: Context) {
        while (running) {
            try {
                val job = jobQueue.poll(1, TimeUnit.SECONDS) ?: continue
                val result = offloadToBestPeer(ctx, job.modId, job.payload)
                job.reply(result)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                OhlLog.i(TAG, "job processor error: ${e.message}")
            }
        }
    }

    /** Queue an offload job for async processing. [reply] is called on the worker thread. */
    fun enqueueOffload(ctx: Context, modId: Int, payload: ByteArray, reply: (ByteArray) -> Unit) {
        if (!allowRemoteCompute(ctx)) {
            reply(ByteArray(0))
            return
        }
        jobQueue.add(OffloadJob(modId, payload, reply))
    }

    // ---------------------------------------------------------------- beacon

    private fun beaconLoop(ctx: Context) {
        beaconSocket = try {
            DatagramSocket().apply { broadcast = true; reuseAddress = true }
        } catch (e: SocketException) {
            OhlLog.i(TAG, "beacon socket failed: ${e.message}")
            return
        }
        val addr = InetAddress.getByName("255.255.255.255")
        while (running) {
            try {
                val json = beaconJson(ctx)
                val pkt = DatagramPacket(json.toByteArray(StandardCharsets.UTF_8),
                    json.length, addr, BEACON_PORT)
                beaconSocket?.send(pkt)
            } catch (e: Exception) {
                OhlLog.i(TAG, "beacon send failed: ${e.message}")
            }
            Thread.sleep(BEACON_INTERVAL_MS)
        }
    }

    private fun beaconJson(ctx: Context): String {
        val mod = ModuleRegistry.all().map { it.id.toInt() }
        val ver = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (_: Exception) {
            BuildConfig.VERSION_NAME
        }
        val sensors = ModuleRegistry.all().map { it.key }.toList()
        return buildString {
            append("{")
            append("\"deviceId\":\"$deviceId\",")
            append("\"name\":\"${escape(deviceName)}\",")
            append("\"port\":$OHWL_PORT,")
            append("\"abi\":\"${Build.SUPPORTED_ABIS.joinToString(",")}\",")
            append("\"sdk\":${android.os.Build.VERSION.SDK_INT},")
            append("\"rooms\":${myRooms().map { "\"$it\"" }.joinToString(",")},")
            append("\"modules\":[$mod],")
            append("\"sensors\":${sensors.joinToString { "\"$it\"" }},")
            append("${resourcesJson().toString().substring(1)}")
            append("\"isRelay\":$isRelay")
            append("}")
        }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    // ---------------------------------------------------------------- listener

    private fun listenLoop() {
        listenSocket = try {
            DatagramSocket(BEACON_PORT).apply { reuseAddress = true }
        } catch (e: SocketException) {
            OhlLog.i(TAG, "listen socket failed (port in use?): ${e.message}")
            return
        }
        val buf = ByteArray(8192)
        while (running) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                listenSocket?.receive(pkt)
            } catch (e: SocketException) {
                if (running) OhlLog.i(TAG, "listen receive failed: ${e.message}")
                break
            }
            val json = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
            runCatching { parseBeacon(json, pkt.address.hostAddress) }.onFailure {
                OhlLog.i(TAG, "bad beacon from ${pkt.address}: ${it.message}")
            }
        }
    }

    private fun parseBeacon(json: String, fromHost: String) {
        val deviceId = field(json, "deviceId") ?: return
        if (deviceId == this.deviceId) return // ignore our own beacon
        val port = fieldInt(json, "port") ?: OHWL_PORT
        val abi = field(json, "abi").orEmpty()
        val sdk = fieldInt(json, "sdk") ?: 0
        val ver = field(json, "version").orEmpty()
        val name = field(json, "name") ?: fromHost
        val roomsList = fieldList(json, "rooms")
        val modList = fieldListInt(json, "modules")
        val sensorList = fieldList(json, "sensors")
        val relay = fieldBool(json, "isRelay")
        val resMap = parseResources(json)
        peers[deviceId] = Peer(deviceId, name, fromHost, port, abi, sdk, roomsList, modList, ver, System.currentTimeMillis(), relay, sensorList, resMap)
        // Auto-track rooms this peer advertises (so we can suggest joining).
        for (r in roomsList) {
            rooms.getOrPut(r) { LabRoom(r, "", mutableSetOf(), System.currentTimeMillis()) }
        }
        OhlLog.i(TAG, "peer $deviceId ($fromHost) rooms=$roomsList relay=$relay sensors=$sensorList resources=${resMap.size}")
    }

    private fun parseResources(json: String): Map<String, MeshResource> {
        val result = mutableMapOf<String, MeshResource>()
        return try {
            val obj = JSONObject(json)
            val arr = obj.optJSONArray("resources") ?: return result
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val type = item.optString("type", "")
                val name = item.optString("name", "")
                val desc = item.optString("description", "")
                val avail = item.optBoolean("available", false)
                result[type] = MeshResource(type, name, desc, avail, System.currentTimeMillis())
            }
            result
        } catch (e: Exception) {
            OhlLog.i(TAG, "resource parse failed: ${e.message}")
            result
        }
    }

    private fun fieldBool(json: String, key: String): Boolean {
        val token = "\"$key\":"
        val i = json.indexOf(token) ?: return false
        val start = i + token.length
        return if (start < json.length) json.substring(start, start + 1) == "t" else false
    }

    private fun field(json: String, key: String): String? {
        val token = "\"$key\":\""
        val i = json.indexOf(token) ?: return null
        val start = i + token.length
        val end = json.indexOf('"', start) ?: return null
        return json.substring(start, end)
    }

    private fun fieldInt(json: String, key: String): Int? {
        val token = "\"$key\":"
        val i = json.indexOf(token) ?: return null
        val start = i + token.length
        var end = start
        while (end < json.length && json[end].isDigit()) end++
        return if (end == start) null else json.substring(start, end).toInt()
    }

    private fun fieldList(json: String, key: String): List<String> {
        val token = "\"$key\":["
        val i = json.indexOf(token) ?: return emptyList()
        val start = i + token.length
        val end = json.indexOf(']', start) ?: return emptyList()
        return json.substring(start, end).split(',').map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() }
    }

    private fun fieldListInt(json: String, key: String): List<Int> =
        fieldList(json, key).mapNotNull { it.toIntOrNull() }

    private fun passphraseHash(p: String?): String {
        if (p.isNullOrBlank()) return ""
        return MessageDigest.getInstance("SHA-256").digest(p.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(b: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256")
        d.update(b)
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------- data classes

    data class Peer(
        val deviceId: String,
        val name: String,
        val host: String,
        val port: Int,
        val abi: String,
        val sdk: Int,
        val rooms: List<String>,
        val modules: List<Int>,
        val version: String,
        val lastSeen: Long,
        val isRelay: Boolean = false,
        val sensors: List<String> = emptyList(),
        val resources: Map<String, MeshResource> = emptyMap<String, MeshResource>()
    )

    data class LabRoom(
        val id: String,
        val passphraseHash: String,
        val members: MutableSet<String>,
        val joinedAt: Long
    )

    /** A resource this device or a peer is willing to share. */
    data class MeshResource(
        val type: String,          // e.g. "accelerometer", "npu_pack", "storage", "compute"
        val name: String,          // e.g. "LSM6DS3 Accelerometer"
        val description: String,   // human-readable description
        val available: Boolean,    // currently available for sharing
        val lastSeen: Long         // timestamp
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("type", type)
            .put("name", name)
            .put("description", description)
            .put("available", available)
    }

    /** Aggregated view of a resource pooled across multiple peers. */
    data class PooledResource(
        val type: String,
        val name: String,
        val description: String,
        val available: Boolean,
        var providers: MutableSet<String>,
        var providerCount: Int,
        var lastSeen: Long
    )

    private data class CachedResult(val result: ByteArray, val ts: Long)
    private data class CachedSensor(val snapshot: JSONObject, val ts: Long)
    private data class OffloadJob(val modId: Int, val payload: ByteArray, val reply: (ByteArray) -> Unit)
}