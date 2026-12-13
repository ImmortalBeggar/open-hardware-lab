package com.openhwlab.modules

import android.content.Context
import android.os.Build
import com.openhwlab.BuildConfig
import com.openhwlab.core.AppCtx
import com.openhwlab.core.ElasticHardwareProbe
import com.openhwlab.core.HardwareModule
import com.openhwlab.core.ModuleRegistry
import com.openhwlab.core.MeshLabManager
import com.openhwlab.core.NpuPacks
import com.openhwlab.core.OhlLog
import com.openhwlab.core.UpdateManager
import com.openhwlab.core.DontPanicController
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Doctor module — live self-diagnostics over OHWL v2 (`OP_DOCTOR = 0x7E`) and via
 * `ptilo.py doctor`.
 *
 * Runs entirely on-device, sends nothing to Ptilo's servers (there are none), and
 * reports only what this device can verify itself. Designed so the user (or an agent
 * driving ptilo.py over the mesh) can check health, versions, delegate state, and mesh
 * peer state without root, adb, or installing anything extra.
 *
 * Id 0x7E is intentionally adjacent to OP_DONT_PANIC (0x7F): "doctor" is the first
 * thing you reach for when something isn't behaving.
 */
class DoctorModule : HardwareModule {

    override val id: Byte = 0x7E
    override val key: String = "doctor"
    override val displayName: String = "Doctor / self-diagnostics"
    override val category: String = "System"
    override val description: String = "Live device health: versions, modules, NPU delegates, mesh peers, storage."
    override val requiresPermission: String? = null
    override val minTier = ElasticHardwareProbe.DeviceTier.TIER_MINUS_1_MICRO

    override var isEnabled: Boolean = true
    override var isTermuxExposed: Boolean = true
    override var sampleRateHz: Int = 0
    override var lastError: String? = null

    override fun isSupported(context: Context): Boolean = true

    override fun start(context: Context): Boolean { return true }
    override fun stop() {}

    override fun snapshot(): FloatArray = FloatArray(0)

    private val charset = StandardCharsets.UTF_8

    override fun execute(payload: ByteArray): ByteArray {
        val ctx = AppCtx.get() ?: return "{\"ok\":false,\"error\":\"no app context\"}".toByteArray(charset)
        val cmd = runCatching { String(payload, charset).trim().lowercase() }.getOrDefault("status")
        return when (cmd) {
            "status", "health", "check", "" -> statusJson().toByteArray(charset)
            "short" -> shortStatus().toByteArray(charset)
            else -> "{\"error\":\"unknown doctor command\",\"try\":[\"status\",\"short\"]}".toByteArray(charset)
        }
    }

    override fun statusJson(): String {
        val ctx = AppCtx.get() ?: return "{\"ok\":false,\"error\":\"no app context\"}"
        val o = JSONObject()
        try {
            o.put("key", key)
            o.put("protocol", "OHWL v2")
            o.put("appVersion", BuildConfig.VERSION_NAME)
            o.put("appVersionCode", BuildConfig.VERSION_CODE)
            o.put("sdk", Build.VERSION.SDK_INT)
            o.put("abi", android.os.Build.SUPPORTED_ABIS.joinToString(","))
            o.put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            o.put("is64Bit", android.os.Build.SUPPORTED_ABIS.any { s -> s.contains("64") })

            // Modules
            val mods = ModuleRegistry.all()
            val modArr = JSONArray()
            for (m in mods) {
                modArr.put(
                    JSONObject()
                        .put("id", String.format("0x%02X", m.id))
                        .put("key", m.key)
                        .put("name", m.displayName)
                        .put("enabled", m.isEnabled)
                        .put("supported", runCatching { m.isSupported(ctx) }.getOrDefault(false))
                        .put("exposed", m.isTermuxExposed)
                        .put("error", m.lastError ?: JSONObject.NULL)
                )
            }
            o.put("moduleCount", mods.size)
            o.put("enabledCount", ModuleRegistry.enabledCount())
            o.put("modules", modArr)

            // Panic state
            o.put("panicked", DontPanicController.isPanicked.get())

            // NPU / delegate state
            runCatching {
                val cat = NpuPacks.catalog(ctx, allowNetwork = false)
                val dev = NpuPacks.device()
                val pack = NpuPacks.installedPackForDevice(ctx, cat, dev)
                o.put("npuDevice", dev.prettySoc)
                o.put("npuVendor", dev.vendor)
                o.put("npuHtp", dev.htp ?: JSONObject.NULL)
                o.put("npuAbi", dev.abiFamily)
                o.put("npuPack", pack?.id ?: JSONObject.NULL)
                o.put("npuPackDir", NpuPacks.libraryDirForDevice(ctx, cat, dev)?.absolutePath ?: JSONObject.NULL)
                o.put("npuPackCount", NpuPacks.installedPacks(ctx).size)
                o.put("npuInstalledBytes", NpuPacks.installedBytes(ctx))
                o.put("npuCacheBytes", NpuPacks.cacheBytes(ctx))
                o.put("npuAutoOpen", NpuPacks.autoOpen(ctx))
            }

            // LiteRT
            o.put("liteRtCompiled", com.openhwlab.modules.LiteRtBridge().compiledModelAvailable())
            o.put("liteRtGpu", com.openhwlab.modules.LiteRtBridge().gpuDelegateAvailable())

            // Mesh
            runCatching {
                o.put("meshDeviceId", MeshLabManager.deviceId)
                o.put("meshPeers", MeshLabManager.peers().size)
                o.put("meshRooms", MeshLabManager.myRooms().size)
                o.put("meshAllowRemoteCompute", MeshLabManager.allowRemoteCompute(ctx))
                o.put("meshPeerList", JSONArray(MeshLabManager.peers().map { p ->
                    JSONObject().put("id", p.deviceId).put("name", p.name).put("host", "${p.host}:${p.port}")
                        .put("modules", JSONArray(p.modules.map { String.format("0x%02X", it) }))
                }))
            }

            // Storage / updates
            o.put("delegatesRoot", NpuPacks.delegatesRoot(ctx).absolutePath)
            o.put("updateChannel", UpdateManager.channel(ctx))
            o.put("updateLastCheck", UpdateManager.lastCheck(ctx))

            o.put("ok", true)
        } catch (t: Throwable) {
            o.put("ok", false)
            o.put("error", t.message ?: t.javaClass.simpleName)
            OhlLog.i("doctor", "status failed: ${t.message}")
        }
        return o.toString()
    }

    private fun shortStatus(): String {
        val ctx = AppCtx.get() ?: return "no app context"
        return buildString {
            append("Ptilo ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\n")
            append("OHWL v2 • ${android.os.Build.SUPPORTED_ABIS.joinToString(",")} • SDK ${Build.VERSION.SDK_INT}\n")
            append("device: ${Build.MANUFACTURER} ${Build.MODEL}\n")
            append("modules: ${ModuleRegistry.enabledCount()}/${ModuleRegistry.all().size} enabled, ")
            append("panicked=${DontPanicController.isPanicked.get()}\n")
            runCatching {
                val dev = NpuPacks.device()
                val pack = NpuPacks.installedPackForDevice(ctx, NpuPacks.catalog(ctx, allowNetwork = false), dev)
                append("NPU: ${dev.prettySoc} (${dev.vendor}) • pack=${pack?.id ?: "none"} • ")
                append("LiteRT compiled=${LiteRtBridge().compiledModelAvailable()}\n")
            }.onFailure { append("NPU: unavailable\n") }
            runCatching {
                append("mesh: peers=${MeshLabManager.peers().size} rooms=${MeshLabManager.myRooms().size} ")
                append("allowRemoteCompute=${MeshLabManager.allowRemoteCompute(ctx)}\n")
            }.onFailure { append("mesh: unavailable\n") }
            append("update channel: ${UpdateManager.channel(ctx)}\n")
        }
    }
}
