package com.openhwlab.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.openhwlab.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * In-app beta update channel.
 *
 * The point: stop side-loading every prototype build by hand. The app asks GitHub for the
 * newest release, picks the APK for this device's ABI, downloads it, and hands it to the
 * system installer. Nothing is installed silently — the user always taps INSTALL in the
 * Android package installer.
 *
 * Channels:
 *   stable -> newest published release (prereleases ignored)
 *   beta   -> newest release including prereleases
 *
 * Only the official repo is trusted; the download URL must be on github.com / githubusercontent.com
 * and the file must look like a zip (APK) before we offer it.
 */
object UpdateManager {

    private const val PREFS = "ohl_prefs"
    private const val KEY_CHANNEL = "update_channel"
    private const val KEY_LAST_CHECK = "update_last_check"
    private const val KEY_LAST_SEEN = "update_last_seen"

    private const val OWNER = "ImmortalBeggar"
    private const val REPO = "ptilo"
    private const val API = "https://api.github.com/repos/$OWNER/$REPO/releases?per_page=20"
    private const val ALLOWED_HOSTS = "github.com|objects.githubusercontent.com|githubusercontent.com"

    const val CHANNEL_STABLE = "stable"
    const val CHANNEL_BETA = "beta"

    const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000

    data class Release(
        val tag: String,
        val versionName: String,
        val version: List<Int>,            // base version, e.g. [0, 21, 0]
        val prerelease: Boolean,
        val prereleaseSegments: List<Int>, // e.g. [2] for beta.2, [] for stable
        val notes: String,
        val assetName: String,
        val assetUrl: String,
        val assetSize: Long,
        val publishedAt: String
    ) {
        /** True only when this release's base version is strictly newer than this app. */
        val isNewerThanThisApp: Boolean get() = compare(version, appVersion()) > 0
    }

    // ------------------------------------------------------------------ preferences
    fun channel(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CHANNEL, CHANNEL_BETA) ?: CHANNEL_BETA

    fun setChannel(ctx: Context, channel: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CHANNEL, if (channel == CHANNEL_STABLE) CHANNEL_STABLE else CHANNEL_BETA)
            .apply()
    }

    fun lastCheck(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_CHECK, 0L)

    fun shouldAutoCheck(ctx: Context): Boolean =
        System.currentTimeMillis() - lastCheck(ctx) > CHECK_INTERVAL_MS

    // ------------------------------------------------------------------ version helpers
    /** BuildConfig.VERSION_NAME includes the flavor suffix, e.g. "0.16.0-arm64". */
    fun appVersionName(): String = BuildConfig.VERSION_NAME.substringBefore('-')

    private fun appVersion(): List<Int> = parse(appVersionName())

    /**
     * "0.17.0" -> [0, 17, 0]. Trailing non-numeric segments contribute nothing.
     * (The caller strips the "v" prefix and any "-beta.N" suffix before calling.)
     */
    private fun parse(v: String): List<Int> =
        v.trim().split('.')
            .mapNotNull { seg -> seg.takeWhile(Char::isDigit).toIntOrNull() }
            .ifEmpty { listOf(0) }

    /** "beta.2" -> [2]; "rc" -> [-1]; "" -> [-1]. A prerelease always ranks below stable. */
    private fun parsePrerelease(pre: String): List<Int> =
        if (pre.isBlank()) listOf(-1)
        else pre.trim().split('.')
            .mapNotNull { seg -> seg.takeWhile(Char::isDigit).toIntOrNull() }
            .ifEmpty { listOf(-1) }

    private fun compare(a: List<Int>, b: List<Int>): Int {
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    private fun abiToken(): String {
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        return if (abi.contains("64")) "arm64" else "arm32"
    }

    // ------------------------------------------------------------------ network
    /**
     * Fetch the newest release for the selected channel, regardless of whether it is
     * newer than what is installed. Null when the API call fails.
     */
    fun latest(ctx: Context, channel: String = channel(ctx)): Release? {
        val body = httpGet(API) ?: return null
        val arr = JSONArray(body)
        val abi = abiToken()
        val found = ArrayList<Release>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            if (r.optBoolean("draft", false)) continue
            val pre = r.optBoolean("prerelease", false)
            if (channel == CHANNEL_STABLE && pre) continue
            val tag = r.optString("tag_name", "")
            val assets = r.optJSONArray("assets") ?: JSONArray()
            var asset: JSONObject? = null
            for (a in 0 until assets.length()) {
                val candidate = assets.optJSONObject(a) ?: continue
                val name = candidate.optString("name", "")
                if (!name.endsWith(".apk", true) || !name.contains(abi, true)) continue
                asset = candidate
                break
            }
            val chosen = asset ?: continue
            val full = tag.removePrefix("v")
            val base = full.substringBefore('-')
            val preTail = full.substringAfter('-')
            found += Release(
                tag = tag,
                versionName = base,
                version = parse(base),
                prerelease = preTail.isNotEmpty(),
                prereleaseSegments = parsePrerelease(preTail),
                notes = r.optString("body", ""),
                assetName = chosen.optString("name", ""),
                assetUrl = chosen.optString("browser_download_url", ""),
                assetSize = chosen.optLong("size", 0L),
                publishedAt = r.optString("published_at", "")
            )
        }

        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_CHECK, System.currentTimeMillis())
            .apply()

        return found.reduceOrNull { best, next ->
            val c = compare(next.version, best.version)
            when {
                c > 0 -> next
                c < 0 -> best
                // same version: the stable release wins over a prerelease
                next.prerelease && !best.prerelease -> best
                else -> next
            }
        }
    }

    /** Newest release, but only when it is actually newer than this build. */
    fun check(ctx: Context, channel: String = channel(ctx)): Release? =
        latest(ctx, channel)?.takeIf { it.isNewerThanThisApp }

    private fun httpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenHardwareLab/${appVersionName()}")
            }
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (t: Throwable) {
            OhlLog.i("update", "check failed: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ------------------------------------------------------------------ download
    fun downloadDir(ctx: Context): File =
        File(ctx.cacheDir, "updates").apply { mkdirs() }

    fun installedOrDownloaded(ctx: Context, r: Release): File? {
        val f = File(downloadDir(ctx), r.assetName)
        return if (f.isFile && f.length() > 0 && looksLikeApk(f)) f else null
    }

    private fun looksLikeApk(f: File): Boolean {
        if (f.length() < 1024) return false
        return try {
            f.inputStream().use { ins ->
                val b = ByteArray(2); val n = ins.read(b)
                n == 2 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()
            }
        } catch (t: Throwable) { false }
    }

    /**
     * Stream the APK to cache. [onProgress] is called with 0..100 (or -1 when the server
     * does not send a length). Returns the file, or null on any failure.
     */
    fun download(
        ctx: Context,
        r: Release,
        onProgress: (Int) -> Unit = {}
    ): File? {
        if (!isAllowedUrl(r.assetUrl)) {
            OhlLog.i("update", "refusing non-GitHub URL: ${r.assetUrl}")
            return null
        }
        val dir = downloadDir(ctx)
        val part = File(dir, r.assetName + ".part")
        val out = File(dir, r.assetName)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(r.assetUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "OpenHardwareLab/${appVersionName()}")
            }
            if (conn.responseCode !in 200..299) return null
            // contentLengthLong is API 24; minSdk is 21, so read the header instead.
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
                ?: r.assetSize
            var read = 0L
            part.outputStream().use { fos ->
                conn.inputStream.use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        read += n
                        if (total > 0) onProgress(((read * 100) / total).toInt().coerceIn(0, 100))
                        else onProgress(-1)
                    }
                }
            }
            if (part.length() < 1024 || !looksLikeApk(part)) {
                part.delete(); return null
            }
            if (out.exists()) out.delete()
            if (!part.renameTo(out)) { part.copyTo(out, overwrite = true); part.delete() }
            onProgress(100)
            OhlLog.i("update", "downloaded ${out.name} (${out.length()} B)")
            out
        } catch (t: Throwable) {
            OhlLog.i("update", "download failed: ${t.message}")
            runCatching { part.delete() }
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun isAllowedUrl(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
        return ALLOWED_HOSTS.split('|').any { host == it || host.endsWith(".$it") }
    }

    fun sha256(f: File): String = try {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = ins.read(buf); if (n < 0) break; d.update(buf, 0, n) }
        }
        d.digest().joinToString("") { "%02x".format(it) }
    } catch (t: Throwable) { "" }

    // ------------------------------------------------------------------ install
    /** True when Android will let this app open the package installer. */
    fun canInstall(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return ctx.packageManager.canRequestPackageInstalls()
    }

    /** System settings page where the user grants "install unknown apps" for this app. */
    fun openInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * Hand the APK to the system installer. The user must still confirm; this never
     * installs anything by itself.
     */
    fun install(ctx: Context, apk: File): Boolean {
        if (!apk.isFile || !looksLikeApk(apk)) return false
        if (!canInstall(ctx)) { openInstallPermission(ctx); return false }
        return try {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
            } else Uri.fromFile(apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        } catch (t: Throwable) {
            OhlLog.i("update", "install failed: ${t.message}")
            false
        }
    }

    fun installedVersionLine(): String {
        val pkg = appVersionName()
        return "installed $pkg (${abiToken()})"
    }
}
