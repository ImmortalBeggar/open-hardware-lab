package com.openhwlab.core

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

object DontPanicController {
    val isPanicked = AtomicBoolean(false)
    private val hooks = CopyOnWriteArrayList<() -> Unit>()

    fun registerPanicHook(hook: () -> Unit) { hooks.add(hook) }

    fun triggerDontPanic() {
        isPanicked.set(true)
        hooks.forEach { runCatching { it() } }
    }

    fun resetPanicState() { isPanicked.set(false) }
}

interface HardwareModule {
    val id: Byte
    val key: String
    val displayName: String
    val category: String
    val description: String
    val requiresPermission: String?
    val minTier: ElasticHardwareProbe.DeviceTier

    var isEnabled: Boolean
    var isTermuxExposed: Boolean
    var sampleRateHz: Int
    var lastError: String?

    fun isSupported(context: Context): Boolean
    fun start(context: Context): Boolean
    fun stop()
    /** Non-blocking snapshot. Safe for the UI thread. */
    fun snapshot(): FloatArray

    /**
     * Snapshot that may wait briefly for a first sample. Only socket/stream callers use
     * this; the UI must use [snapshot] so it can never block on a slow sensor.
     */
    fun snapshotBlocking(maxWaitMs: Long): FloatArray = snapshot()

    fun execute(payload: ByteArray): ByteArray = ByteArray(0)
    fun statusJson(): String = "{}"

    /** Highest achievable rate in Hz for rate-adjustable modules (0 = not adjustable). */
    fun maxRateHz(): Int = 0
}

object ModuleRegistry {
    private val modules = linkedMapOf<Byte, HardwareModule>()
    private val lock = Any()

    init {
        DontPanicController.registerPanicHook { disableAllImmediate() }
    }

    fun register(m: HardwareModule) = synchronized(lock) { modules[m.id] = m }

    /** Register only if that id is free. Lets every registrar run any number of times. */
    fun registerIfAbsent(m: HardwareModule) = synchronized(lock) {
        if (!modules.containsKey(m.id)) modules[m.id] = m
    }
    fun get(id: Byte): HardwareModule? = synchronized(lock) { modules[id] }
    fun getByKey(key: String): HardwareModule? = synchronized(lock) { modules.values.firstOrNull { it.key == key } }
    fun all(): List<HardwareModule> = synchronized(lock) { modules.values.toList() }

    fun setModuleState(id: Byte, enable: Boolean, exposeTermux: Boolean? = null): Int {
        if (enable && DontPanicController.isPanicked.get()) return -2
        val mod = synchronized(lock) { modules[id] } ?: return -1
        synchronized(mod) {
            exposeTermux?.let { mod.isTermuxExposed = it }
            if (enable && !mod.isEnabled) {
                val ctx = AppCtx.get() ?: return -3
                if (!mod.isSupported(ctx)) { mod.lastError = "not supported on this device"; return -4 }
                val ok = runCatching { mod.start(ctx) }.getOrElse { mod.lastError = it.message; false }
                if (!ok) return -5
                mod.isEnabled = true
                mod.lastError = null
            } else if (!enable && mod.isEnabled) {
                runCatching { mod.stop() }
                mod.isEnabled = false
            }
        }
        return 0
    }

    fun disableAllImmediate() {
        val list = synchronized(lock) { modules.values.toList() }
        list.forEach { mod ->
            synchronized(mod) {
                runCatching { if (mod.isEnabled) mod.stop() }
                mod.isEnabled = false
            }
        }
    }

    fun enabledCount(): Int = synchronized(lock) { modules.values.count { it.isEnabled } }

    fun monotonicNanos(): Long = SystemClock.elapsedRealtimeNanos()
}

/** Tiny holder for app context so modules/registry can be used from service. */
object AppCtx {
    @Volatile private var ctx: Context? = null
    fun init(context: Context) { ctx = context.applicationContext }
    fun get(): Context? = ctx
}
