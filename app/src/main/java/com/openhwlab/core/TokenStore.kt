package com.openhwlab.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.security.SecureRandom

/**
 * Shared token used to authenticate local TCP clients (Termux etc).
 * Written to Downloads/ohl_token.txt so any shell can discover it automatically.
 */
object TokenStore {
    private const val PREFS = "ohl_prefs"
    private const val KEY = "token"
    const val FILE_NAME = "ohl_token.txt"

    const val DEFAULT_PORT = 47820

    fun token(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var t = prefs.getString(KEY, null)
        if (t.isNullOrBlank()) {
            t = randomHex(16)
            prefs.edit().putString(KEY, t).apply()
        }
        return t
    }

    fun regenerate(ctx: Context): String {
        val t = randomHex(16)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, t).apply()
        writeToDownloads(ctx, t)
        return t
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        val sb = StringBuilder(bytes * 2)
        for (x in b) sb.append("%02x".format(x))
        return sb.toString()
    }

    /** Publish the token as a plain file in shared Downloads so shells can read it. */
    fun writeToDownloads(ctx: Context, token: String) = writeTextToDownloads(ctx, FILE_NAME, token)

    /**
     * Write a small text file to shared Downloads so any shell can read it without
     * storage permissions. Used for the token and for crash reports.
     */
    fun writeTextToDownloads(ctx: Context, name: String, text: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                // Remove previous copy of the same name.
                runCatching {
                    resolver.delete(
                        collection,
                        "${MediaStore.Downloads.DISPLAY_NAME}=?",
                        arrayOf(name)
                    )
                }
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri: Uri? = resolver.insert(collection, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    OhlLog.i("token", "$name written to Downloads")
                    return
                }
            }
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val f = File(dir, name)
            f.writeText(text)
            OhlLog.i("token", "$name written to ${f.absolutePath}")
        } catch (t: Throwable) {
            OhlLog.i("token", "could not publish $name: ${t.message}")
        }
    }
}
