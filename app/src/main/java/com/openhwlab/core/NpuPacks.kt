package com.openhwlab.core

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Universal vendor-delegate manager.
 *
 * Android does not expose the NPU to other apps: an app can only accelerate models it
 * loads itself, through a runtime such as LiteRT. The runtime needs two vendor pieces:
 *   - a compiler plugin + dispatch library (LiteRT, usually Apache-2.0), and
 *   - the vendor runtime itself (Qualcomm QNN, MediaTek adapters, Google Tensor).
 *
 * Those runtimes are large (QNN is ~81 MB compressed for one HTP version) and often
 * proprietary, so they are not bundled in the APK. This object detects the SoC, offers
 * the matching pack, downloads it from the official vendor/Google source, verifies the
 * pinned SHA-256, extracts the `.so` files into app-private storage and reports where
 * LiteRT should look. Open packs can install automatically; proprietary packs always
 * need a tap and a license acknowledgement.
 *
 * Nothing here is a mirror: the catalog only stores official URLs plus hashes.
 */
object NpuPacks {

    private const val PREFS = "ohl_prefs"
    private const val KEY_AUTO_OPEN = "npu_auto_open"
    private const val KEY_CATALOG = "npu_catalog_json"
    private const val KEY_CATALOG_AT = "npu_catalog_at"
    private const val ASSET = "delegate_catalog.json"
    private const val REMOTE = "https://raw.githubusercontent.com/ImmortalBeggar/ptilo/main/delegate_catalog.json"
    private const val REMOTE_FALLBACK = "https://raw.githubusercontent.com/ImmortalBeggar/open-hardware-lab/main/delegate_catalog.json"
    private const val MAX_CATALOG_AGE_MS = 24L * 60 * 60 * 1000

    private val ALLOWED_HOSTS = setOf(
        "dl.google.com",
        "repo1.maven.org",
        "github.com",
        "objects.githubusercontent.com",
        "raw.githubusercontent.com",
        "softwarecenter.qualcomm.com"
    )

    // ---------------------------------------------------------------- device detection

    data class Device(
        val manufacturer: String,
        val model: String,
        val socManufacturer: String,
        val socModel: String,
        val platform: String,
        val hardware: String,
        val abi: String,
        val abiFamily: String,
        val sdk: Int,
        val vendor: String,
        val htp: Int?,
    ) {
        val is64: Boolean get() = abiFamily == "arm64-v8a"
        val prettySoc: String
            get() = listOf(socManufacturer, socModel).filter { it.isNotBlank() }
                .joinToString(" ").ifBlank { platform.ifBlank { hardware } }
        fun toJson(): JSONObject = JSONObject()
            .put("manufacturer", manufacturer)
            .put("model", model)
            .put("socManufacturer", socManufacturer)
            .put("socModel", socModel)
            .put("platform", platform)
            .put("hardware", hardware)
            .put("abi", abi)
            .put("abiFamily", abiFamily)
            .put("sdk", sdk)
            .put("vendor", vendor)
            .put("htp", htp ?: JSONObject.NULL)
            .put("prettySoc", prettySoc)
    }

    /** Build.SOC_MODEL / SOC_MANUFACTURER only exist on API 31+, so read them reflectively. */
    private fun buildField(name: String): String = runCatching {
        Build::class.java.getField(name).get(null) as? String ?: ""
    }.getOrDefault("")

    private fun systemProperty(key: String): String = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        val m = c.getMethod("get", String::class.java)
        m.invoke(null, key) as? String ?: ""
    }.getOrDefault("")

    private fun cpuInfoHardware(): String = runCatching {
        File("/proc/cpuinfo").readLines()
            .firstOrNull { it.startsWith("Hardware", true) }
            ?.substringAfter(':')?.trim().orEmpty()
    }.getOrDefault("")

    fun device(): Device {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        val socManufacturer = buildField("SOC_MANUFACTURER")
        val socModel = buildField("SOC_MODEL")
        val platform = listOf(
            systemProperty("ro.board.platform"),
            systemProperty("ro.soc.model"),
            Build.HARDWARE.orEmpty()
        ).firstOrNull { it.isNotBlank() } ?: cpuInfoHardware()
        val hardware = Build.HARDWARE.orEmpty()
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val family = when {
            abi.contains("64") -> "arm64-v8a"
            abi.startsWith("armeabi") -> "armeabi-v7a"
            else -> abi
        }
        val vendor = vendorOf(manufacturer, socManufacturer, platform, hardware)
        return Device(
            manufacturer = manufacturer,
            model = model,
            socManufacturer = socManufacturer,
            socModel = socModel,
            platform = platform,
            hardware = hardware,
            abi = abi,
            abiFamily = family,
            sdk = Build.VERSION.SDK_INT,
            vendor = vendor,
            htp = htpOf(platform, socModel, hardware)
        )
    }

    private fun vendorOf(manufacturer: String, socManufacturer: String, platform: String, hardware: String): String {
        val hay = "$manufacturer $socManufacturer $platform $hardware".lowercase()
        val p = platform.lowercase()
        return when {
            hay.contains("qualcomm") || Regex("^(sm|msm|qcs|sdm|apq|waipio|taro|lahaina|kona|kalama|pineapple|sun|volcano)").containsMatchIn(p) -> "qualcomm"
            hay.contains("mediatek") || p.startsWith("mt") || hay.contains("dimensity") || hay.contains("helio") -> "mediatek"
            hay.contains("google") || hay.contains("tensor") || p in setOf("zuma", "zumapro", "laguna", "deepspace", "oriole", "raven", "panther", "cheetah", "lynx") -> "google"
            hay.contains("samsung") || hay.contains("exynos") -> "samsung"
            hay.contains("intel") -> "intel"
            hay.contains("unisoc") || hay.contains("spreadtrum") -> "unisoc"
            else -> "unknown"
        }
    }

    /**
     * Best-effort HTP generation. Vendors do not expose this as a property, so we map
     * board codenames and part numbers. A wrong guess is harmless: the NPU attempt fails
     * and LiteRT falls back to GPU/CPU; the UI lets the user try another version.
     */
    private fun htpOf(platform: String, socModel: String, hardware: String): Int? {
        val hay = "$platform $socModel $hardware".lowercase()
        val table = linkedMapOf(
            "sm8850" to 85, "volcano" to 85,
            "sm8750" to 81, "sun" to 81,
            "sm8650" to 79, "sm8635" to 79, "pineapple" to 79,
            "sm8550" to 75, "sm7475" to 75, "kalama" to 75, "qcs8550" to 75,
            "sm8475" to 73, "sm8450" to 73, "taro" to 73, "waipio" to 73,
            "sm7325" to 69, "sm6375" to 69, "sm6225" to 69, "qcm6490" to 69,
            "sm8350" to 68, "sm8250" to 68, "sm8150" to 68,
            "msm8998" to 68, "sdm845" to 68, "lahaina" to 68, "kona" to 68
        )
        for ((token, htp) in table) if (hay.contains(token)) return htp
        return null
    }

    // ---------------------------------------------------------------- catalog model

    data class Artifact(
        val name: String,
        val url: String,
        val sha256: String,
        val size: Long,
        val license: String,
        val licenseUrl: String,
        val include: List<String>,
    )

    data class Pack(
        val id: String,
        val title: String,
        val short: String,
        val vendor: String,
        val abi: String,
        val open: Boolean,
        val auto: Boolean,
        val htp: Int?,
        val platforms: List<String>,
        val downloadMb: Double,
        val installedMb: Double,
        val license: String,
        val licenseUrl: String,
        val notes: String,
        val artifacts: List<Artifact>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("short", short)
            .put("vendor", vendor)
            .put("abi", abi)
            .put("open", open)
            .put("htp", htp ?: JSONObject.NULL)
            .put("license", license)
            .put("installedMb", installedMb)
            .put("notes", notes)
    }

    data class Catalog(
        val version: Int,
        val updated: String,
        val fromNetwork: Boolean,
        val packs: List<Pack>,
    )

    data class Result(val ok: Boolean, val message: String, val dir: File? = null)

    fun autoOpen(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_OPEN, true)

    fun setAutoOpen(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_OPEN, on).apply()
    }

    fun catalog(ctx: Context, forceNetwork: Boolean = false, allowNetwork: Boolean = true): Catalog {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_CATALOG, null)
        val cachedAt = prefs.getLong(KEY_CATALOG_AT, 0L)
        val fresh = cached != null && System.currentTimeMillis() - cachedAt < MAX_CATALOG_AGE_MS
        if (!forceNetwork && fresh) {
            runCatching { return parseCatalog(cached!!, fromNetwork = false) }
        }
        if (allowNetwork && (forceNetwork || !fresh || cached == null)) {
            for (url in listOf(REMOTE, REMOTE_FALLBACK)) {
                val body = httpGet(url)
                if (body != null) {
                    val parsed = runCatching { parseCatalog(body, fromNetwork = true) }.getOrNull()
                    if (parsed != null && parsed.packs.isNotEmpty()) {
                        prefs.edit().putString(KEY_CATALOG, body)
                            .putLong(KEY_CATALOG_AT, System.currentTimeMillis()).apply()
                        return parsed
                    }
                }
            }
        }
        if (cached != null) runCatching { return parseCatalog(cached, fromNetwork = false) }
        val body = runCatching { ctx.assets.open(ASSET).bufferedReader().use { it.readText() } }.getOrNull()
        return if (body != null) parseCatalog(body, fromNetwork = false)
        else Catalog(0, "", false, emptyList())
    }

    private fun parseCatalog(body: String, fromNetwork: Boolean): Catalog {
        val o = JSONObject(body)
        val arr = o.optJSONArray("packs") ?: JSONArray()
        val packs = ArrayList<Pack>()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val arts = ArrayList<Artifact>()
            val aa = p.optJSONArray("artifacts") ?: JSONArray()
            for (j in 0 until aa.length()) {
                val a = aa.optJSONObject(j) ?: continue
                val inc = ArrayList<String>()
                val ia = a.optJSONArray("include") ?: JSONArray()
                for (k in 0 until ia.length()) inc.add(ia.optString(k))
                arts.add(
                    Artifact(
                        name = a.optString("name"),
                        url = a.optString("url"),
                        sha256 = a.optString("sha256").lowercase(),
                        size = a.optLong("size", 0L),
                        license = a.optString("license"),
                        licenseUrl = a.optString("licenseUrl"),
                        include = inc
                    )
                )
            }
            packs.add(
                Pack(
                    id = p.optString("id"),
                    title = p.optString("title"),
                    short = p.optString("short"),
                    vendor = p.optString("vendor"),
                    abi = p.optString("abi", "arm64-v8a"),
                    open = p.optBoolean("open", false),
                    auto = p.optBoolean("auto", false),
                    htp = if (p.isNull("htp")) null else p.optInt("htp"),
                    platforms = (p.optJSONArray("platforms") ?: JSONArray()).let { a ->
                        (0 until a.length()).map { a.optString(it) }
                    },
                    downloadMb = p.optDouble("downloadMb", 0.0),
                    installedMb = p.optDouble("installedMb", 0.0),
                    license = p.optString("license"),
                    licenseUrl = p.optString("licenseUrl"),
                    notes = p.optString("notes"),
                    artifacts = arts
                )
            )
        }
        return Catalog(o.optInt("version", 0), o.optString("updated"), fromNetwork, packs)
    }

    /** Packs that make sense for this device, recommended one first. */
    fun forDevice(cat: Catalog, dev: Device): List<Pack> {
        val candidates = cat.packs.filter { it.abi == dev.abiFamily }
        val vendorMatches = candidates.filter { it.vendor == dev.vendor }
        val pool = if (vendorMatches.isNotEmpty()) vendorMatches else candidates
        val platformMatches = pool.filter { p ->
            p.platforms.any { token ->
                val t = token.lowercase()
                dev.platform.lowercase().startsWith(t) ||
                    dev.socModel.lowercase().startsWith(t) ||
                    dev.hardware.lowercase().startsWith(t)
            }
        }
        val scored = (platformMatches + pool).distinctBy { it.id }.sortedWith(
            compareByDescending<Pack> { p ->
                (if (p.htp != null && dev.htp != null && p.htp == dev.htp) 3 else 0) +
                    (if (platformMatches.any { it.id == p.id }) 2 else 0) +
                    (if (p.vendor == dev.vendor) 1 else 0)
            }.thenBy { it.htp ?: 0 }
        )
        return scored
    }

    fun recommended(cat: Catalog, dev: Device): Pack? =
        forDevice(cat, dev).firstOrNull { dev.vendor == "unknown" || it.vendor == dev.vendor }

    // ---------------------------------------------------------------- installed state

    fun delegatesRoot(ctx: Context): File = File(ctx.filesDir, "delegates").apply { mkdirs() }

    fun installDir(ctx: Context, packId: String): File = File(delegatesRoot(ctx), packId)

    fun isInstalled(ctx: Context, packId: String): Boolean {
        val d = installDir(ctx, packId)
        return d.isDirectory && d.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.isNotEmpty() == true
    }

    fun installedPacks(ctx: Context): List<String> =
        delegatesRoot(ctx).listFiles { f -> f.isDirectory }?.map { it.name }?.sorted() ?: emptyList()

    fun installedPackForDevice(ctx: Context, cat: Catalog, dev: Device): Pack? {
        val packs = forDevice(cat, dev)
        return packs.firstOrNull { isInstalled(ctx, it.id) && (it.htp == null || dev.htp == null || it.htp == dev.htp) }
            ?: packs.firstOrNull { isInstalled(ctx, it.id) }
    }

    fun libraryDirForDevice(ctx: Context, cat: Catalog, dev: Device): File? =
        installedPackForDevice(ctx, cat, dev)?.let { installDir(ctx, it.id) }?.takeIf { it.isDirectory }

    fun installedBytes(ctx: Context): Long = walkBytes(delegatesRoot(ctx))

    fun cacheBytes(ctx: Context): Long = walkBytes(cacheDir(ctx))

    private fun walkBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.listFiles()?.sumOf { walkBytes(it) } ?: 0L
    }

    fun installedSummary(ctx: Context): JSONArray {
        val arr = JSONArray()
        for (id in installedPacks(ctx)) {
            val dir = installDir(ctx, id)
            val manifest = runCatching {
                JSONObject(File(dir, "installed.json").readText())
            }.getOrNull()
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("bytes", walkBytes(dir))
                    .put("files", dir.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.size ?: 0)
                    .put("manifest", manifest ?: JSONObject())
            )
        }
        return arr
    }

    // ---------------------------------------------------------------- download / install

    fun cacheDir(ctx: Context): File = File(ctx.cacheDir, "delegate-packs").apply { mkdirs() }

    private fun cacheFile(ctx: Context, a: Artifact): File =
        File(cacheDir(ctx), a.sha256.ifBlank { a.name }.take(64) + "-" + a.name.substringAfterLast('/').take(48))

    /**
     * Install one pack. Blocking: call from a worker thread. [onProgress] receives a short
     * status line plus 0..100 (or -1 when the server sends no length).
     */
    fun install(ctx: Context, pack: Pack, onProgress: (String, Int) -> Unit = { _, _ -> }): Result {
        val dev = device()
        if (pack.abi != dev.abiFamily) return Result(false, "pack is ${pack.abi}, device is ${dev.abiFamily}")
        if (pack.artifacts.isEmpty()) return Result(false, "pack has no artifacts")
        val tmp = File(delegatesRoot(ctx), "${pack.id}.tmp")
        if (tmp.exists()) tmp.deleteRecursively()
        tmp.mkdirs()
        return try {
            var total = 0L
            for ((i, a) in pack.artifacts.withIndex()) {
                onProgress("${a.name} (${i + 1}/${pack.artifacts.size})", 0)
                val file = ensureArtifact(ctx, a) { pct ->
                    onProgress("${a.name} (${i + 1}/${pack.artifacts.size})", pct)
                } ?: return Result(false, "download failed: ${a.name}")
                val extracted = extract(file, a.include, tmp)
                if (extracted == 0L) return Result(false, "no matching files in ${a.name}")
                total += extracted
            }
            val files = tmp.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.map { it.name } ?: emptyList()
            if (files.isEmpty()) return Result(false, "pack produced no .so files")
            val manifest = pack.toJson()
                .put("installedAt", System.currentTimeMillis())
                .put("bytes", total)
                .put("files", JSONArray(files))
                .put("device", dev.toJson())
            File(tmp, "installed.json").writeText(manifest.toString(2))
            val dest = installDir(ctx, pack.id)
            if (dest.exists()) dest.deleteRecursively()
            if (!tmp.renameTo(dest)) {
                tmp.copyRecursively(dest, overwrite = true)
                tmp.deleteRecursively()
            }
            onProgress("installed ${pack.id}", 100)
            OhlLog.i("npu", "installed delegate ${pack.id} (${total / (1024 * 1024)} MB) at ${dest.absolutePath}")
            Result(true, "installed ${pack.title} (${total / (1024 * 1024)} MB)", dest)
        } catch (t: Throwable) {
            OhlLog.i("npu", "install ${pack.id} failed: ${t.message}")
            Result(false, t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { if (tmp.exists()) tmp.deleteRecursively() }
        }
    }

    fun remove(ctx: Context, packId: String): Result {
        val d = installDir(ctx, packId)
        return try {
            if (!d.exists()) Result(false, "not installed")
            else {
                d.deleteRecursively()
                OhlLog.i("npu", "removed delegate $packId")
                Result(true, "removed $packId")
            }
        } catch (t: Throwable) {
            Result(false, t.message ?: "remove failed")
        }
    }

    /** Delete cached downloads (the 81 MB QNN AAR is reused by every HTP version). */
    fun clearCache(ctx: Context): Result = try {
        cacheDir(ctx).deleteRecursively()
        Result(true, "download cache cleared")
    } catch (t: Throwable) {
        Result(false, t.message ?: "clear failed")
    }

    private fun ensureArtifact(ctx: Context, a: Artifact, onProgress: (Int) -> Unit): File? {
        if (!isAllowed(a.url)) {
            OhlLog.i("npu", "refusing non-official URL: ${a.url}")
            return null
        }
        val f = cacheFile(ctx, a)
        if (f.isFile && f.length() > 0 && (a.sha256.isBlank() || sha256(f) == a.sha256)) return f
        val part = File(f.parentFile, f.name + ".part")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(a.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Ptilo/${UpdateManager.appVersionName()}")
            }
            if (conn.responseCode !in 200..299) return null
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it > 0 } ?: a.size
            var read = 0L
            part.outputStream().use { out ->
                conn.inputStream.use { ins ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) onProgress(((read * 100) / total).toInt().coerceIn(0, 100))
                        else onProgress(-1)
                    }
                }
            }
            if (a.size > 0 && part.length() != a.size) {
                OhlLog.i("npu", "size mismatch for ${a.name}: ${part.length()} != ${a.size}")
                part.delete(); return null
            }
            if (a.sha256.isNotBlank() && sha256(part) != a.sha256) {
                OhlLog.i("npu", "sha256 mismatch for ${a.name}")
                part.delete(); return null
            }
            if (f.exists()) f.delete()
            if (!part.renameTo(f)) { part.copyTo(f, overwrite = true); part.delete() }
            onProgress(100)
            f
        } catch (t: Throwable) {
            OhlLog.i("npu", "download ${a.name} failed: ${t.message}")
            runCatching { part.delete() }
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun extract(zip: File, include: List<String>, outDir: File): Long {
        if (include.isEmpty()) return 0L
        var bytes = 0L
        ZipFile(zip).use { zf ->
            for (entry in zf.entries()) {
                if (entry.isDirectory) continue
                val name = entry.name
                val match = include.any { inc ->
                    if (inc.endsWith("/")) name.startsWith(inc) else name == inc || name.endsWith("/$inc")
                }
                if (!match) continue
                val base = File(name).name
                if (!base.endsWith(".so") || base.contains("..")) continue
                val dest = File(outDir, base)
                zf.getInputStream(entry).use { ins -> dest.outputStream().use { ins.copyTo(it) } }
                bytes += dest.length()
            }
        }
        return bytes
    }

    private fun isAllowed(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
        return ALLOWED_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    fun sha256(f: File): String = try {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        d.digest().joinToString("") { "%02x".format(it) }
    } catch (t: Throwable) {
        ""
    }

    // ---------------------------------------------------------------- offline pack exchange

    fun exportZip(ctx: Context, packId: String): File? {
        val dir = installDir(ctx, packId)
        if (!dir.isDirectory) return null
        val outDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val out = File(outDir, "$packId-ptilo-delegate.zip")
        val files = dir.listFiles { f -> f.isFile } ?: return null
        return try {
            ZipOutputStream(out.outputStream().buffered()).use { zos ->
                for (f in files) {
                    zos.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            OhlLog.i("npu", "exported $packId to ${out.absolutePath}")
            out
        } catch (t: Throwable) {
            OhlLog.i("npu", "export $packId failed: ${t.message}")
            null
        }
    }

    /**
     * Import a zip produced by [exportZip] (or a hand-made pack with .so files and an
     * optional installed.json). This is how a contributor can share support for a device
     * without waiting for an app release.
     */
    fun importZip(ctx: Context, uri: Uri): Result {
        val tmpZip = File(cacheDir(ctx), "import-${System.currentTimeMillis()}.zip")
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { ins ->
                tmpZip.outputStream().use { ins.copyTo(it) }
            } ?: return Result(false, "cannot open file")
            var manifest: JSONObject? = null
            var id = uri.lastPathSegment?.substringAfterLast('/')?.substringBefore('.') ?: ""
            ZipFile(tmpZip).use { zf ->
                val names = zf.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
                val manifestName = names.firstOrNull { it.substringAfterLast('/') == "installed.json" || it.substringAfterLast('/') == "manifest.json" }
                if (manifestName != null) {
                    manifest = runCatching {
                        zf.getInputStream(zf.getEntry(manifestName)).bufferedReader().use { JSONObject(it.readText()) }
                    }.getOrNull()
                    if (manifest?.optString("id").orEmpty().isNotBlank()) id = manifest!!.optString("id")
                }
                if (id.isBlank()) id = "imported-${System.currentTimeMillis() / 1000}"
                if (!id.matches(Regex("[A-Za-z0-9._-]{1,64}"))) return Result(false, "invalid pack id: $id")
                val dest = installDir(ctx, id)
                if (dest.exists()) dest.deleteRecursively()
                dest.mkdirs()
                var n = 0
                for (name in names) {
                    val base = File(name).name
                    if (!base.endsWith(".so") || base.contains("..")) continue
                    zf.getInputStream(zf.getEntry(name)).use { ins ->
                        File(dest, base).outputStream().use { ins.copyTo(it) }
                    }
                    n++
                }
                if (n == 0) {
                    dest.deleteRecursively()
                    return Result(false, "zip contains no .so files")
                }
                val m = manifest ?: JSONObject().put("id", id).put("title", "Imported pack $id")
                m.put("importedAt", System.currentTimeMillis())
                File(dest, "installed.json").writeText(m.toString(2))
                OhlLog.i("npu", "imported delegate $id ($n libraries)")
                return Result(true, "imported $id ($n libraries)", dest)
            }
        } catch (t: Throwable) {
            Result(false, t.message ?: "import failed")
        } finally {
            runCatching { tmpZip.delete() }
        }
    }

    // ---------------------------------------------------------------- auto install

    /**
     * Install the small Apache-2.0 packs that match this device. Never touches
     * proprietary packs. Blocking; call from a worker thread.
     */
    fun autoInstallOpen(ctx: Context, onProgress: (String, Int) -> Unit = { _, _ -> }): List<String> {
        if (!autoOpen(ctx)) return emptyList()
        val dev = device()
        if (!dev.is64) return listOf("arm32: no vendor NPU runtime is published; GPU/CPU only")
        val cat = catalog(ctx)
        val wanted = forDevice(cat, dev).filter { it.open && it.auto && !isInstalled(ctx, it.id) }
        val done = ArrayList<String>()
        for (p in wanted) {
            val r = install(ctx, p, onProgress)
            if (r.ok) done.add(p.id) else done.add("${p.id}: ${r.message}")
        }
        return done
    }

    // ---------------------------------------------------------------- status

    fun status(ctx: Context): JSONObject {
        val dev = device()
        val cat = catalog(ctx)
        val installed = installedPackForDevice(ctx, cat, dev)
        return JSONObject()
            .put("key", "npu_packs")
            .put("device", dev.toJson())
            .put("catalogVersion", cat.version)
            .put("catalogUpdated", cat.updated)
            .put("catalogNetwork", cat.fromNetwork)
            .put("autoOpen", autoOpen(ctx))
            .put("installed", installedSummary(ctx))
            .put("activePack", installed?.id ?: JSONObject.NULL)
            .put("libraryDir", libraryDirForDevice(ctx, cat, dev)?.absolutePath ?: JSONObject.NULL)
            .put("installedBytes", installedBytes(ctx))
            .put("cacheBytes", cacheBytes(ctx))
            .put("delegatesRoot", delegatesRoot(ctx).absolutePath)
    }

    /** Cheap, offline-only summary for the drawer (called on the UI thread). */
    fun statusLine(ctx: Context): String {
        val dev = device()
        val cat = catalog(ctx, allowNetwork = false)
        val inUse = installedPackForDevice(ctx, cat, dev)
        val vendor = dev.vendor.replaceFirstChar { it.uppercase() }
        val htp = dev.htp?.let { " • HTP v$it (guess)" } ?: ""
        return if (inUse != null) "$vendor${htp} • ${inUse.id} installed"
        else "$vendor${htp} • no delegate pack"
    }

    // ---------------------------------------------------------------- HTTP

    private fun httpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                setRequestProperty("User-Agent", "Ptilo/${UpdateManager.appVersionName()}")
            }
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (t: Throwable) {
            OhlLog.i("npu", "catalog fetch failed: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }
}
