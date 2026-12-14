package io.github.depotcore.amphora

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import build.amphora.plugin.FileBroker
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.pluginError
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile

/** Declarative manifest for Valve's headless Steam client runtime (`assets/steamhost/valve-runtime.json`). */
internal data class ValveRuntimePack(
    val pin: String,
    val dirName: String,
    val dockhostAssetPath: String,
    val dockhostStampValue: String,
    val urls: List<String>,
    val archiveSha256: String,
    val steamclient64Sha256: String,
    val files: Map<String, String>,
) {
    val valveStampPath: String get() = "$dirName/.ready"
    val valveStampValue: String get() = "$pin:$steamclient64Sha256"
    val dockhostStampPath: String get() = "$dirName/.dockhost-rev"

    companion object {
        const val DEFAULT_ASSET_PATH = "steamhost/valve-runtime.json"

        fun loadDefault(context: Context): ValveRuntimePack =
            context.assets.open(DEFAULT_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }

        fun parse(jsonText: String): ValveRuntimePack {
            val root = JSONObject(jsonText)
            val schemaVersion = root.optInt("schemaVersion", 0)
            require(schemaVersion == 1) { "Unsupported valve runtime manifest schemaVersion: $schemaVersion" }
            val obj = root.getJSONObject("valveSteam")
            val urlsArr = obj.getJSONArray("urls")
            val urls = List(urlsArr.length()) { urlsArr.getString(it) }
            require(urls.isNotEmpty()) { "valveSteam.urls must not be empty" }
            val filesObj = obj.getJSONObject("files")
            val files = LinkedHashMap<String, String>()
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                files[key.lowercase(Locale.ROOT)] = filesObj.getString(key)
            }
            require(files.isNotEmpty()) { "valveSteam.files must not be empty" }
            return ValveRuntimePack(
                pin = obj.getString("pin"),
                dirName = obj.getString("dirName"),
                dockhostAssetPath = obj.getString("dockhostAssetPath"),
                dockhostStampValue = obj.getString("dockhostStampValue"),
                urls = urls,
                archiveSha256 = obj.getString("archiveSha256"),
                steamclient64Sha256 = obj.getString("steamclient64Sha256"),
                files = files,
            )
        }
    }
}

/**
 * Downloads, verifies (pinned SHA-256), and provisions Valve's headless Steam runtime pack into
 * Amphora's persistent per-plugin `runtimeDir` via [FileBroker].
 *
 * Mirror URLs, pinned hashes, and extracted file mappings are loaded from
 * `assets/steamhost/valve-runtime.json`. Offline ColdClientLoader provisioning lives in
 * `:depotcore-launch-offline`.
 */
internal class SteamRuntimeProvisioner(
    private val context: Context,
    private val pack: ValveRuntimePack = ValveRuntimePack.loadDefault(context.applicationContext),
) {
    private val lock = Any()

    val valveDir: String get() = pack.dirName

    /**
     * Ensures `runtimeDir/<dirName>/` holds `dockhost-x86_64.exe` plus Valve's pinned
     * `steamclient64.dll` / `steamclient.dll` runtime DLLs (verified by exact SHA-256).
     */
    fun ensureValveSteam(runtimeDir: FileBroker) = synchronized(lock) {
        val dir = pack.dirName
        // Always keep the small bundled dockhost-x86_64.exe up to date without re-downloading Valve's 60 MB zip.
        if (!isStamped(runtimeDir, pack.dockhostStampPath, pack.dockhostStampValue) ||
            runtimeDir.stat("$dir/dockhost-x86_64.exe") == null
        ) {
            context.assets.open(pack.dockhostAssetPath).use { input ->
                writeStream(runtimeDir, "$dir/dockhost-x86_64.exe", input)
            }
            writeText(runtimeDir, pack.dockhostStampPath, pack.dockhostStampValue)
        }
        if (isStamped(runtimeDir, pack.valveStampPath, pack.valveStampValue) &&
            runtimeDir.stat("$dir/steamclient64.dll") != null
        ) {
            return@synchronized
        }
        Log.i(TAG, "Provisioning headless Valve Steam runtime (${pack.pin}) into runtimeDir...")
        val dlDir = File(context.cacheDir, "runtime-dl").apply { mkdirs() }
        val archive = File(dlDir, "bins_win32-${pack.pin}.zip")
        try {
            downloadFromMirrors(pack.urls, archive, pack.archiveSha256)
            extractValveBinsZip(archive, runtimeDir)
            writeText(runtimeDir, pack.valveStampPath, pack.valveStampValue)
        } catch (e: PluginException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Valve Steam runtime provisioning failed", e)
            throw PluginException(
                pluginError(
                    PluginError.CODE_NETWORK,
                    "Failed to prepare online Steam runtime: ${e.message ?: e.javaClass.simpleName}",
                    retryable = true,
                ),
            )
        } finally {
            archive.delete()
        }
    }

    private fun extractValveBinsZip(archive: File, runtimeDir: FileBroker) {
        var verifiedClient64 = false
        // Valve prepends a 20-byte header before PK\x03\x04; read from the Central Directory.
        CommonsZipFile.Builder().setFile(archive).get().use { zip ->
            val entries = zip.entries
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val normalized = entry.name.replace('\\', '/').trimStart('/')
                if ('/' in normalized) continue
                val canonicalName = pack.files[normalized.lowercase(Locale.ROOT)] ?: continue
                val sha = zip.getInputStream(entry).use { input ->
                    writeStreamAndHash(runtimeDir, "${pack.dirName}/$canonicalName", input)
                }
                if (canonicalName == "steamclient64.dll") {
                    if (!sha.equals(pack.steamclient64Sha256, ignoreCase = true)) {
                        runCatching { runtimeDir.delete("${pack.dirName}/$canonicalName", recursive = false) }
                        runCatching { runtimeDir.delete(pack.valveStampPath, recursive = false) }
                        throw IOException("steamclient64.dll SHA-256 mismatch: $sha")
                    }
                    verifiedClient64 = true
                }
            }
        }
        if (!verifiedClient64) {
            throw IOException("steamclient64.dll not found in Valve bins archive")
        }
    }

    private fun downloadFromMirrors(urls: List<String>, dest: File, expectedSha256: String) {
        if (dest.isFile && sha256File(dest).equals(expectedSha256, ignoreCase = true)) {
            return
        }
        var lastError: IOException? = null
        for (url in urls) {
            try {
                downloadWithSha256(url, dest, expectedSha256)
                return
            } catch (e: IOException) {
                Log.w(TAG, "Valve runtime mirror failed ($url): ${e.message}")
                lastError = e
            }
        }
        throw lastError ?: IOException("No mirror URLs configured for Valve runtime")
    }

    private fun downloadWithSha256(urlString: String, dest: File, expectedSha256: String) {
        val tmp = File(dest.parentFile, "${dest.name}.part")
        var currentUrl = urlString
        var conn: HttpURLConnection? = null
        try {
            var redirects = 0
            while (true) {
                val next = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "DepotCore/0.3")
                }
                conn = next
                val code = next.responseCode
                if (code in 300..399) {
                    val location = next.getHeaderField("Location")
                        ?: throw IOException("Redirect without Location ($code)")
                    next.disconnect()
                    conn = null
                    if (++redirects > 8) throw IOException("Too many redirects")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    next.disconnect()
                    conn = null
                    throw IOException("HTTP $code downloading runtime pack")
                }
                break
            }
            val digest = MessageDigest.getInstance("SHA-256")
            conn!!.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        digest.update(buf, 0, n)
                        output.write(buf, 0, n)
                    }
                }
            }
            val actual = digest.digest().toHex()
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                tmp.delete()
                throw IOException("Runtime archive SHA-256 mismatch: expected $expectedSha256, got $actual")
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } finally {
            conn?.disconnect()
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun isStamped(broker: FileBroker, relPath: String, expected: String): Boolean {
        val text = readTextOrNull(broker, relPath)?.trim() ?: return false
        return text == expected
    }

    companion object {
        private const val TAG = "SteamRuntimeProv"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000

        private const val WRITE_TRUNCATE_MODE =
            ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_TRUNCATE

        internal fun writeText(broker: FileBroker, relPath: String, text: String) {
            writeBytes(broker, relPath, text.toByteArray(Charsets.UTF_8))
        }

        internal fun writeBytes(broker: FileBroker, relPath: String, bytes: ByteArray) {
            ParcelFileDescriptor.AutoCloseOutputStream(broker.open(relPath, WRITE_TRUNCATE_MODE)).use { out ->
                out.write(bytes)
                out.flush()
            }
        }

        internal fun writeStream(broker: FileBroker, relPath: String, input: InputStream) {
            ParcelFileDescriptor.AutoCloseOutputStream(broker.open(relPath, WRITE_TRUNCATE_MODE)).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }

        internal fun writeStreamAndHash(broker: FileBroker, relPath: String, input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            ParcelFileDescriptor.AutoCloseOutputStream(broker.open(relPath, WRITE_TRUNCATE_MODE)).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
                out.flush()
            }
            return digest.digest().toHex()
        }

        internal fun readTextOrNull(broker: FileBroker, relPath: String): String? {
            if (broker.stat(relPath) == null) return null
            return try {
                ParcelFileDescriptor.AutoCloseInputStream(
                    broker.open(relPath, ParcelFileDescriptor.MODE_READ_ONLY),
                ).use { it.readBytes().toString(Charsets.UTF_8) }
            } catch (_: Exception) {
                null
            }
        }

        private fun sha256File(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().toHex()
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
