package com.openhwlab.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Browser-based Google OAuth (PKCE, loopback redirect).
 *
 * Opens the system browser for sign-in, catches the redirect on http://127.0.0.1:8765/,
 * exchanges the code for an access token, stores it in [CloudDrive].
 *
 * Needs a Google OAuth client ID (Desktop/installed-app type) configured in prefs.
 * The client secret is NOT required for PKCE.
 */
object GoogleAuth {

    private const val PREFS = "ohl_prefs"
    private const val KEY_CLIENT_ID = "gdrive_client_id"
    private const val REDIRECT = "http://127.0.0.1:8765/oauth2callback"
    private const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val AUTH = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN = "https://oauth2.googleapis.com/token"

    fun clientId(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CLIENT_ID, "") ?: ""

    fun setClientId(ctx: Context, id: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CLIENT_ID, id.trim()).apply()
    }

    data class Result(val ok: Boolean, val email: String? = null, val error: String? = null)

    /** Start the browser sign-in flow. Runs blocking (network + local server); call off UI thread. */
    fun signIn(ctx: Context): Result {
        val cid = clientId(ctx).trim()
        if (cid.isEmpty()) return Result(false, error = "Set a Google OAuth Client ID first (Desktop app type).")

        val verifier = random(64)
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val state = random(24)

        val authUrl = Uri.parse(AUTH).buildUpon()
            .appendQueryParameter("client_id", cid)
            .appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("state", state)
            .build().toString()

        val server = try { ServerSocket(8765) } catch (t: Throwable) {
            return Result(false, error = "Cannot listen on 127.0.0.1:8765: ${t.message}")
        }

        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)

            server.soTimeout = 120_000
            val socket = server.accept()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: ""
            // consume headers
            while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break }

            val path = requestLine.split(" ").getOrNull(1) ?: ""
            val uri = Uri.parse("http://localhost$path")
            val code = uri.getQueryParameter("code")
            val err = uri.getQueryParameter("error")
            val gotState = uri.getQueryParameter("state")

            val body = when {
                err != null -> "Sign-in failed: $err. You can close this tab."
                code == null -> "No code received. You can close this tab."
                gotState != state -> "State mismatch. You can close this tab."
                else -> "Ptilo is linked. You can close this tab and return to the app."
            }
            val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n$body"
            socket.getOutputStream().write(resp.toByteArray())
            socket.close()

            if (err != null) return Result(false, error = err)
            if (code == null) return Result(false, error = "no code in redirect")
            if (gotState != state) return Result(false, error = "state mismatch")

            return exchange(ctx, cid, code, verifier)
        } catch (t: Throwable) {
            return Result(false, error = t.message ?: "sign-in failed")
        } finally {
            runCatching { server.close() }
        }
    }

    private fun exchange(ctx: Context, cid: String, code: String, verifier: String): Result {
        val conn = (URL(TOKEN).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        val form = "client_id=${enc(cid)}&code=${enc(code)}&code_verifier=${enc(verifier)}&redirect_uri=${enc(REDIRECT)}&grant_type=authorization_code"
        OutputStreamWriter(conn.outputStream).use { it.write(form) }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
        conn.disconnect()
        if (status !in 200..299) return Result(false, error = "token exchange HTTP $status: ${text.take(200)}")
        val o = JSONObject(text)
        val token = o.optString("access_token", "")
        if (token.isEmpty()) return Result(false, error = "no access_token")
        CloudDrive.setToken(ctx, token, null)
        // best-effort email fetch
        val email = runCatching { fetchEmail(token) }.getOrNull()
        if (email != null) CloudDrive.setToken(ctx, token, email)
        return Result(true, email = email)
    }

    private fun fetchEmail(token: String): String? {
        val conn = (URL("https://www.googleapis.com/oauth2/v2/userinfo").openConnection() as HttpURLConnection).apply {
            setRequestProperty("Authorization", "Bearer $token")
            connectTimeout = 10000
            readTimeout = 10000
        }
        val text = conn.inputStream.bufferedReader().use(BufferedReader::readText)
        conn.disconnect()
        return JSONObject(text).optString("email", null)
    }

    private fun random(n: Int): String {
        val bytes = ByteArray(n)
        SecureRandom().nextBytes(bytes)
        return b64url(bytes)
    }

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}
