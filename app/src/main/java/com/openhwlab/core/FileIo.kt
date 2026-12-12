package com.openhwlab.core

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Where the daemon writes files that Termux can pull back (camera JPEGs, WAV recordings,
 * shader PNGs). Stored in the app's own external files dir, which needs no storage
 * permission on any Android version. Reads are restricted to that dir + cache so the
 * OPTIONAL file op can never be used to read arbitrary app data.
 */
object FileIo {

    fun outDir(context: Context): File =
        File(context.getExternalFilesDir(null), "OpenHwLab/out").apply { mkdirs() }

    /** Resolve [path] only if it is inside the app's external files dir or cache. */
    fun resolveReadable(context: Context, path: String): File? {
        if (path.isBlank()) return null
        val target = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        val roots = listOfNotNull(
            context.getExternalFilesDir(null)?.canonicalFile,
            context.cacheDir?.canonicalFile,
        )
        val inside = roots.any { root ->
            target.path == root.path || target.path.startsWith(root.path + File.separator)
        }
        return if (inside) target else null
    }

    /** Timestamped, collision-free file name like "cam-20261210-013045.jpg". */
    fun uniqueName(dir: File, prefix: String, ext: String): File {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var f = File(dir, "$prefix-$ts.$ext")
        var i = 1
        while (f.exists()) {
            f = File(dir, "$prefix-$ts-${i++}.$ext")
        }
        return f
    }

    /** Write little-endian 16-bit mono PCM as a WAV file. Returns the file. */
    fun writeWav(dir: File, samples: ShortArray, sampleRate: Int): File {
        val f = uniqueName(dir, "rec", "wav")
        val dataLen = samples.size * 2
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataLen)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)                       // PCM chunk size
        header.putShort(1)                      // format = PCM
        header.putShort(1)                      // channels = mono
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)           // byte rate
        header.putShort(2)                      // block align
        header.putShort(16)                     // bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataLen)
        f.outputStream().use { out ->
            out.write(header.array())
            val buf = java.nio.ByteBuffer.allocate(dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (s in samples) buf.putShort(s)
            out.write(buf.array())
        }
        return f
    }
}
