package com.openhwlab.core

/**
 * OHWL binary protocol (little-endian), shared by the Android daemon and the Termux SDK.
 *
 * Transport: TCP 127.0.0.1:47820 (loopback only). Unix abstract sockets are blocked by SELinux
 * for cross-app clients, so TCP + a shared token is used instead. First request must be HELLO
 * carrying the token (readable at Downloads/OHL/ohl_token.txt).
 *
 * Request  (client -> daemon):
 *   magic[4]='OHWL' | ver(u8)=2 | op(u8) | mod(u8) | flags(u8) | len(u32 LE) | payload[len]
 *
 * Response (daemon -> client):
 *   magic[4]='OHWL' | ver(u8)=2 | status(u8) | mod(u8) | flags(u8) | ts_ns(u64 LE) | len(u32 LE) | payload[len]
 *
 * Push streaming: after HELLO a client may send OP_SUBSCRIBE (payload = rate_hz u32 LE,
 * 0 = module default) to turn the connection into a one-way stream. Each sample is a
 * normal response frame with FLAG_PUSH set in the flags byte, ts_ns = sample time and
 * payload = the module's f32 snapshot array (identical layout to OP_SNAPSHOT). The client
 * stops the stream with OP_UNSUBSCRIBE (or by closing the socket).
 */
object Protocol {
    const val VERSION: Byte = 2
    const val MAGIC = "OHWL"
    const val HEADER_REQ = 12
    const val HEADER_RESP = 20
    const val MAX_PAYLOAD = 256 * 1024

    // Ops
    const val OP_PING: Byte = 0x00
    const val OP_SCAN: Byte = 0x01
    const val OP_LIST: Byte = 0x02
    const val OP_TOGGLE: Byte = 0x03
    const val OP_EXEC: Byte = 0x04
    const val OP_SNAPSHOT: Byte = 0x05
    const val OP_SNAPSHOT_ALL: Byte = 0x06
    const val OP_INFO: Byte = 0x07
    const val OP_HELLO: Byte = 0x08
    const val OP_LOGS: Byte = 0x09

    /** Read a chunk of a file the daemon produced. Payload: offset(u32) + path. */
    const val OP_FILE: Byte = 0x0A

    /** List the daemon's output directory: "name\tsize" per line. */
    const val OP_FILES: Byte = 0x0B

    /**
     * Mesh compute offload. Payload: modId(u8) + module payload bytes.
     * Asks a capable mesh peer to run the module locally and return the OHWL response frame.
     */
    const val OP_COMPUTE_OFFLOAD: Byte = 0x44

    /** Start a push stream. Payload: rate_hz (u32 LE, 0 = module default). */
    const val OP_SUBSCRIBE: Byte = 0x0C

    /** Stop the active push stream on this connection. */
    const val OP_UNSUBSCRIBE: Byte = 0x0D

    /** Apply the tier-aware safe-default module loadout. */
    const val OP_DEFAULTS: Byte = 0x0E

    /**
     * Beta update channel. Payload is a small text command, reply is JSON:
     *   "check"            newest release for the current channel
     *   "check beta"       newest release for a specific channel
     *   "channel"          current channel
     *   "channel beta"     switch channel
     * Installing always needs the user in the app; this op never installs anything.
     */
    const val OP_UPDATE: Byte = 0x19

    /**
     * Consent policy for external clients. Payload is text:
     *   "status" | "mode ask|allow|deny" | "allow <label>" | "deny <label>"
     *   "clear <label>" | "clear"
     * Changing policy is itself a sensitive operation (prompt in ASK mode); "status" is read-only.
     */
    const val OP_ACCESS: Byte = 0x1A
    const val OP_DONT_PANIC: Byte = 0x7F

    /**
     * Live self-diagnostics (Doctor module, id 0x7E). Payload is a text command:
     *   "status"  / "health"  / "check"   full JSON status
     *   "short"   one-line summary
     * Adjacent to OP_DONT_PANIC (0x7F): doctor is the first thing you reach for.
     */
    const val OP_DOCTOR: Byte = 0x7E

    /**
     * Relay forward (0x45). Used by the mesh online relay: a peer asks a relay to
     * forward an OHWL v2 frame to a target peer that is behind NAT. Payload is a
     * complete OHWL v2 request frame (built by Protocol.buildRequestFrame). The
     * relay unpacks, forwards to the target, and returns the target's response.
     */
    const val OP_RELAY_FORWARD: Byte = 0x45

    /**
     * Sensor query (0x46). Ask a mesh peer for a live sensor snapshot.
     * Payload: sensor_module_id (1 byte) + optional rate_hz (4 bytes LE).
     * Response: OHWL v2 frame with the sensor's FloatArray snapshot.
     * Opt-in: the responding device must have "share sensors" enabled.
     */
    const val OP_SENSOR_QUERY: Byte = 0x46

    /**
     * Resource announce (0x47). Broadcast in beacons: what resources this device
     * is willing to share with the mesh (sensors, storage, compute, NPU packs).
     * Payload is a JSON object describing resource types and availability.
     */
    const val OP_RESOURCE_ANNOUNCE: Byte = 0x47

    /**
     * Resource offer (0x48). Direct offer from one peer to another for a specific
     * resource. Payload: targetDeviceId + NUL + resource JSON.
     */
    const val OP_RESOURCE_OFFER: Byte = 0x48

    // Status
    const val ST_OK: Byte = 0x00
    const val ST_BAD_REQUEST: Byte = 0x01
    const val ST_NOT_FOUND: Byte = 0x02
    const val ST_DENIED: Byte = 0x03
    const val ST_NOT_ENABLED: Byte = 0x04
    const val ST_PANICKED: Byte = 0x05
    const val ST_INTERNAL: Byte = 0x06
    const val ST_TOO_LARGE: Byte = 0x07

    // Toggle flags
    const val FLAG_ENABLE = 0x01
    const val FLAG_EXPOSE_TERMUX = 0x02
    const val FLAG_EXPOSE_SET = 0x04

    /** Response flag: unsolicited stream sample, not the reply to a request. */
    const val FLAG_PUSH = 0x01

    fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    fun leLong(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((b[off + i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    fun putLeInt(out: ByteArray, off: Int, v: Int) {
        out[off] = (v and 0xFF).toByte()
        out[off + 1] = ((v ushr 8) and 0xFF).toByte()
        out[off + 2] = ((v ushr 16) and 0xFF).toByte()
        out[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun putLeLong(out: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) out[off + i] = ((v ushr (8 * i)) and 0xFF).toByte()
    }

    /**
     * Build an OHWL v2 request frame: magic|ver|op|mod|flags|lenLE|payload.
     */
    fun buildRequestFrame(op: Byte, mod: Byte, flags: Byte, payload: ByteArray): ByteArray {
        val out = ByteArray(HEADER_REQ + payload.size)
        out[0] = 'O'.code.toByte()
        out[1] = 'H'.code.toByte()
        out[2] = 'W'.code.toByte()
        out[3] = 'L'.code.toByte()
        out[4] = VERSION
        out[5] = op
        out[6] = mod
        out[7] = flags
        putLeInt(out, 8, payload.size)
        payload.copyInto(out, 12)
        return out
    }
}
