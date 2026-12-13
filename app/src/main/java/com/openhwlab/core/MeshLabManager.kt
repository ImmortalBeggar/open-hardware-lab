package com.openhwlab.core

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.random.Random
import com.openhwlab.BuildConfig
import com.openhwlab.core.Protocol

/**
 * Mesh Labs foundation.
 *
 * Turns Ptilo into a peer of a local mesh: each instance broadcasts a JSON presence
 * beacon on UDP, listens for beacons from other Ptilo instances, and keeps a table of
 * reachable peers plus the "lab rooms" they belong to. Peers can speak OHWL v2 to each
 * other over plain TCP (the same 47820 loopback protocol, just aimed at a remote host).
 *
 * Design goals:
 *   - No central server, no root, no cloud account. Peer-to-peer by default.
 *   - Discovery is pluggable (UDP broadcast today; mDNS / manual host:port later).
 *   - Compute offload is opt-in: a device never runs a remote job unless the user
 *     enables "allow remote compute".
 *   - Everything is JSON + OHWL v2, so a contributor can swap the transport without
 *     touching the protocol.
 *
 * Nothing here sends data to Ptilo's servers (there are none). All traffic stays on the
 * local network unless the user manually adds a remote peer.
 */
object MeshLabManager {

    private const val TAG = "meshlab"
    private const val BEACON_PORT = 47821
    private const val OHWL_PORT = 47820
    private const val BEACON_INTERVAL_MS = 5000L
    private const val PEER_STALE_MS = 30000L
    private const val PREFS = "ohl_prefs"
    private const val KEY_ALLOW_REMOTE_COMPUTE = "mesh_allow_remote_compute"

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

    private val peers = ConcurrentHashMap<String, Peer>()
    private val rooms = ConcurrentHashMap<String, LabRoom>()
    private var beaconSocket: DatagramSocket? = null
    private var listenSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var running = false
    private val io = Executors.newFixedThreadPool(2, { r -> Thread(r, "meshlab-$r") })

    /** All known peers, freshest first. */
    fun peers(): List<Peer> = peers.values.toList().sortedByDescending { it.lastSeen }

    /** Peers currently joined to [roomId]. */
    fun peersInRoom(roomId: String): List<Peer> =
        rooms[roomId]?.members?.asSequence()?.mapNotNull { peers[it] }?.toList() ?: emptyList()

    /** Rooms this device has joined. */
    fun myRooms(): List<String> = rooms.keys.toList()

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

    /** Opt-in: may this device run jobs offloaded by mesh peers? Default off. */
    fun allowRemoteCompute(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_REMOTE_COMPUTE, false)

    fun setAllowRemoteCompute(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ALLOW_REMOTE_COMPUTE, on).apply()
        OhlLog.i(TAG, "allow remote compute = $on")
    }

    /** Best peer in a shared room that advertises [moduleId]. Sorted by freshness. */
    fun findCapablePeer(moduleId: Int): Peer? = peers().firstOrNull { p ->
        p.modules.contains(moduleId) && sharedRoom(p) != null
    }

    private fun sharedRoom(p: Peer): String? =
        myRooms().firstOrNull { r -> p.rooms.contains(r) }

    /**
     * Ask [peer] to run module [modId] with [payload] over OHWL v2, and return the peer's
     * raw response frame. The peer must be running Ptilo with the OpenHwLabService.
     * Returns an empty byte array on any failure.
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

    /** Add a peer manually (host:port) when discovery can't reach it. */
    fun addManualPeer(host: String, port: Int = OHWL_PORT, label: String? = null) {
        val id = "manual-${host.hashCode()}"
        peers[id] = Peer(id, label.orEmpty(), host, port, "", 0, emptyList(), emptyList(), "", System.currentTimeMillis())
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
        OhlLog.i(TAG, "mesh started deviceId=$deviceId")
    }

    fun stop() {
        running = false
        io.shutdownNow()
        try { multicastLock?.release() } catch (_: Exception) {}
        try { beaconSocket?.close() } catch (_: Exception) {}
        try { listenSocket?.close() } catch (_: Exception) {}
        multicastLock = null
        beaconSocket = null
        listenSocket = null
        OhlLog.i(TAG, "mesh stopped")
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
        return buildString {
            append("{")
            append("\"deviceId\":\"$deviceId\",")
            append("\"name\":\"${escape(deviceName)}\",")
            append("\"port\":$OHWL_PORT,")
            append("\"abi\":\"${Build.SUPPORTED_ABIS.joinToString(",")}\",")
            append("\"sdk\":${android.os.Build.VERSION.SDK_INT},")
            append("\"rooms\":${myRooms().map { "\"$it\"" }.joinToString(",")},")
            append("\"modules\":[$mod],")
            append("\"version\":\"$ver\"")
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
        peers[deviceId] = Peer(deviceId, name, fromHost, port, abi, sdk, roomsList, modList, ver, System.currentTimeMillis())
        // Auto-track rooms this peer advertises (so we can suggest joining).
        for (r in roomsList) {
            rooms.getOrPut(r) { LabRoom(r, "", mutableSetOf(), System.currentTimeMillis()) }
        }
        OhlLog.i(TAG, "peer $deviceId ($fromHost) rooms=$roomsList")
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
        val lastSeen: Long
    )

    data class LabRoom(
        val id: String,
        val passphraseHash: String,
        val members: MutableSet<String>,
        val joinedAt: Long
    )
}
