package com.openhwlab.core

import android.content.Context
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal Google Drive uploader (REST v3, multipart upload).
 *
 * Auth: a bearer access token stored in prefs (set by the user via "Link account" / paste).
 * Full browser OAuth needs a Google Cloud OAuth client ID registered by the project owner;
 * once that exists, the token can be obtained in-app. Until then, a token pasted from
 * OAuth Playground / `gcloud auth print-access-token` works for testing.
 *
 * Scope needed: https://www.googleapis.com/auth/drive.file
 */
object CloudDrive {

    private const val PREFS = "ohl_prefs"
    private const val KEY_TOKEN = "gdrive_token"
    private const val KEY_EMAIL = "gdrive_email"
    private const val KEY_FOLDER = "gdrive_folder"

    fun token(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)
            ?.trim()?.takeIf { it.isNotEmpty() }

    fun email(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_EMAIL, null)

    fun setToken(ctx: Context, token: String?, email: String? = null) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TOKEN, token?.trim())
            .putString(KEY_EMAIL, email?.trim())
            .apply()
    }

    fun folder(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_FOLDER, "Ptilo") ?: "Ptilo"

    fun setFolder(ctx: Context, name: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_FOLDER, name.trim()).apply()
    }

    fun isLinked(ctx: Context): Boolean = token(ctx) != null

    data class UploadResult(val ok: Boolean, val id: String? = null, val name: String? = null, val error: String? = null)

    /**
     * Upload a local file to Google Drive (simple multipart, creates a new file).
     * Runs network I/O — call off the main thread.
     */
    fun upload(ctx: Context, file: File, mime: String = "application/octet-stream"): UploadResult {
        val tok = token(ctx) ?: return UploadResult(false, error = "no Google Drive token linked")
        if (!file.isFile) return UploadResult(false, error = "file not found: ${file.name}")
        return try {
            val boundary = "ptilo-" + System.currentTimeMillis()
            val meta = JSONObject().put("name", file.name)
            // Place uploads in the configured folder (created on first use, best-effort).
            val folderId = runCatching { ensureFolder(tok, folder(ctx)) }.getOrNull()
            if (folderId != null) meta.put("parents", org.json.JSONArray().put(folderId))
            val bodyStart = ("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
                    + meta.toString() + "\r\n"
                    + "--$boundary\r\nContent-Type: $mime\r\n\r\n").toByteArray()
            val bodyEnd = "\r\n--$boundary--\r\n".toByteArray()
            val total = bodyStart.size.toLong() + file.length() + bodyEnd.size
            val conn = (URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,webViewLink")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15000
                readTimeout = 60000
                setRequestProperty("Authorization", "Bearer $tok")
                setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
                setFixedLengthStreamingMode(total)
            }
            BufferedOutputStream(conn.outputStream).use { out ->
                out.write(bodyStart)
                file.inputStream().use { it.copyTo(out) }
                out.write(bodyEnd)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            conn.disconnect()
            if (code in 200..299) {
                val o = JSONObject(resp)
                UploadResult(true, id = o.optString("id"), name = o.optString("name", file.name))
            } else {
                UploadResult(false, error = "HTTP $code: ${resp.take(200)}")
            }
        } catch (t: Throwable) {
            UploadResult(false, error = t.message ?: "upload failed")
        }
    }

    /** Find or create a Drive folder by name; returns its id or null. */
    private fun ensureFolder(tok: String, name: String): String? {
        val clean = name.trim().ifEmpty { "Ptilo" }
        val q = java.net.URLEncoder.encode(
            "name = '$clean' and mimeType = 'application/vnd.google-apps.folder' and trashed = false",
            "UTF-8"
        )
        val listUrl = URL("https://www.googleapis.com/drive/v3/files?q=$q&fields=files(id,name)&pageSize=1")
        val list = (listUrl.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Authorization", "Bearer $tok")
            connectTimeout = 10000
            readTimeout = 15000
        }
        val listCode = list.responseCode
        val listText = (if (listCode in 200..299) list.inputStream else list.errorStream)
            ?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
        list.disconnect()
        if (listCode in 200..299) {
            val files = JSONObject(listText).optJSONArray("files")
            if (files != null && files.length() > 0) return files.getJSONObject(0).optString("id")
        }
        val body = JSONObject()
            .put("name", clean)
            .put("mimeType", "application/vnd.google-apps.folder")
            .toString().toByteArray()
        val create = (URL("https://www.googleapis.com/drive/v3/files?fields=id")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Authorization", "Bearer $tok")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connectTimeout = 10000
            readTimeout = 15000
        }
        create.outputStream.use { it.write(body) }
        val createCode = create.responseCode
        val createText = (if (createCode in 200..299) create.inputStream else create.errorStream)
            ?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
        create.disconnect()
        if (createCode !in 200..299) return null
        return JSONObject(createText).optString("id", null)
    }
}
