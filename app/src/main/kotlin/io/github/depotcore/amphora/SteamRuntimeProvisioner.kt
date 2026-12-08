package io.github.depotcore.amphora

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import build.amphora.plugin.FileBroker
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.pluginError
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile

/**
 * Downloads, verifies (pinned SHA-256), and provisions Steam runtime packs into Amphora's
 * persistent per-plugin `runtimeDir` via [FileBroker].
 *
 * Neither Valve binaries nor `gbe_fork` binaries are bundled into the APK (except the 41 KB
 * `dockhost-x86_64.exe` launcher with full GPL-3.0 + Madeira Converter Exception notices in
 * `assets/steamhost/`); large runtime packs are fetched on demand on the user's device.
 */
internal class SteamRuntimeProvisioner(private val context: Context) {
    private val lock = Any()

    /** Ensures `runtimeDir/coldclient/` holds the verified `gbe_fork` ColdClientLoader pack. */
    fun ensureColdClient(runtimeDir: FileBroker) = synchronized(lock) {
        if (isStamped(runtimeDir, COLDCLIENT_STAMP_PATH, COLDCLIENT_STAMP_VALUE) &&
            runtimeDir.stat("$COLDCLIENT_DIR/steamclient_loader_x64.exe") != null &&
            runtimeDir.stat("$COLDCLIENT_DIR/steamclient64.dll") != null
        ) {
            return@synchronized
        }
        Log.i(TAG, "Provisioning ColdClientLoader ($GBE_TAG) into runtimeDir...")
        val dlDir = File(context.cacheDir, "runtime-dl").apply { mkdirs() }
        val archive = File(dlDir, "gbe-$GBE_TAG.7z")
        try {
            downloadWithSha256(GBE_URL, archive, GBE_ARCHIVE_SHA256)
            extractColdClient7z(archive, runtimeDir)
            writeText(runtimeDir, COLDCLIENT_STAMP_PATH, COLDCLIENT_STAMP_VALUE)
        } catch (e: PluginException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "ColdClientLoader provisioning failed", e)
            throw PluginException(
                pluginError(
                    PluginError.CODE_NETWORK,
                    "Failed to prepare offline Steam runtime: ${e.message ?: e.javaClass.simpleName}",
                    retryable = true,
                ),
            )
        } finally {
            archive.delete()
        }
    }

    /**
     * Ensures `runtimeDir/valve-steam/` holds `dockhost-x86_64.exe` plus Valve's pinned `202601`
     * `steamclient64.dll` / `steamclient.dll` runtime DLLs (verified by exact SHA-256).
     */
    fun ensureValveSteam(runtimeDir: FileBroker) = synchronized(lock) {
        // Always keep the small bundled dockhost-x86_64.exe up to date without re-downloading Valve's 60 MB zip.
        if (!isStamped(runtimeDir, DOCKHOST_STAMP_PATH, DOCKHOST_STAMP_VALUE) ||
            runtimeDir.stat("$VALVE_DIR/dockhost-x86_64.exe") == null
        ) {
            context.assets.open("steamhost/dockhost-x86_64.exe").use { input ->
                writeStream(runtimeDir, "$VALVE_DIR/dockhost-x86_64.exe", input)
            }
            writeText(runtimeDir, DOCKHOST_STAMP_PATH, DOCKHOST_STAMP_VALUE)
        }
        if (isStamped(runtimeDir, VALVE_STAMP_PATH, VALVE_STAMP_VALUE) &&
            runtimeDir.stat("$VALVE_DIR/steamclient64.dll") != null
        ) {
            return@synchronized
        }
        Log.i(TAG, "Provisioning headless Valve Steam runtime ($VALVE_PIN) into runtimeDir...")
        val dlDir = File(context.cacheDir, "runtime-dl").apply { mkdirs() }
        val archive = File(dlDir, "bins_win32-$VALVE_PIN.zip")
        try {
            // Download & verify Valve's official pinned bins_win32.zip.
            downloadWithSha256(VALVE_BINS_URL, archive, VALVE_BINS_ARCHIVE_SHA256)
            extractValveBinsZip(archive, runtimeDir)
            writeText(runtimeDir, VALVE_STAMP_PATH, VALVE_STAMP_VALUE)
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

    private fun extractColdClient7z(archive: File, runtimeDir: FileBroker) {
        var extractedCount = 0
        SevenZFile.Builder().setFile(archive).get().use { sevenZ ->
            while (true) {
                val entry = sevenZ.nextEntry ?: break
                if (entry.isDirectory) continue
                val normalized = entry.name.replace('\\', '/').trimStart('/')
                if (!normalized.startsWith(GBE_PREFIX)) continue
                val rel = normalized.removePrefix(GBE_PREFIX)
                if (rel !in COLDCLIENT_FILES) continue
                val targetRel = "$COLDCLIENT_DIR/$rel"
                writeStream(runtimeDir, targetRel, sevenZ.getInputStream(entry))
                extractedCount++
            }
        }
        if (extractedCount < 4) {
            throw IOException("Incomplete gbe_fork archive (extracted $extractedCount files)")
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
                val canonicalName = VALVE_ESSENTIAL_FILES[normalized.lowercase(Locale.ROOT)] ?: continue
                val sha = zip.getInputStream(entry).use { input ->
                    writeStreamAndHash(runtimeDir, "$VALVE_DIR/$canonicalName", input)
                }
                if (canonicalName == "steamclient64.dll") {
                    if (!sha.equals(VALVE_STEAMCLIENT64_SHA256, ignoreCase = true)) {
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

    private fun downloadWithSha256(urlString: String, dest: File, expectedSha256: String) {
        if (dest.isFile && sha256File(dest).equals(expectedSha256, ignoreCase = true)) {
            return
        }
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
                    setRequestProperty("User-Agent", "DepotCore/0.1")
                }
                val code = next.responseCode
                if (code in 300..399) {
                    val location = next.getHeaderField("Location")
                        ?: throw IOException("Redirect without Location ($code)")
                    next.disconnect()
                    if (++redirects > 8) throw IOException("Too many redirects")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    next.disconnect()
                    throw IOException("HTTP $code downloading runtime pack")
                }
                conn = next
                break
            }
            val digest = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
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

        const val COLDCLIENT_DIR = "coldclient"
        private const val GBE_TAG = "release-2026_09_27"
        private const val GBE_URL =
            "https://github.com/Detanup01/gbe_fork/releases/download/$GBE_TAG/emu-win-release-vs22.7z"
        private const val GBE_ARCHIVE_SHA256 =
            "300186c34f49a9ea75b33ce2af299267cc1dad0225cf45e81a229578d4e11c85"
        private const val GBE_PREFIX = "release/steamclient_experimental/"
        private const val COLDCLIENT_STAMP_PATH = "$COLDCLIENT_DIR/.ready"
        private const val COLDCLIENT_STAMP_VALUE = "$GBE_TAG:$GBE_ARCHIVE_SHA256"

        private val COLDCLIENT_FILES = setOf(
            "steamclient_loader_x64.exe",
            "steamclient_loader_x86.exe",
            "steamclient64.dll",
            "steamclient.dll",
            "GameOverlayRenderer64.dll",
            "GameOverlayRenderer.dll",
            "extra_dlls/steamclient_extra_x64.dll",
            "extra_dlls/steamclient_extra_x86.dll",
        )

        const val VALVE_DIR = "valve-steam"
        private const val VALVE_PIN = "202601"
        private const val VALVE_BINS_URL =
            "https://client-update.akamai.steamstatic.com/bins_win32.zip.23e34a6d4b10596a44561a5100dac5585d2517da"
        private const val VALVE_BINS_ARCHIVE_SHA256 =
            "8b712b2a3412a9066b7725f4e1c5cef9a7ca5b187b6585a5b92d25d09df0ba62"
        private const val VALVE_STEAMCLIENT64_SHA256 =
            "71b391fe9f3e2006cbc81a5c75eef3eb4186012deabfdb2c8b7e8d4850ecf640"
        private const val VALVE_STAMP_PATH = "$VALVE_DIR/.ready"
        private const val VALVE_STAMP_VALUE = "$VALVE_PIN:$VALVE_STEAMCLIENT64_SHA256"
        private const val DOCKHOST_STAMP_PATH = "$VALVE_DIR/.dockhost-rev"
        private const val DOCKHOST_STAMP_VALUE = "gui-v2:a349e205f386"

        private val VALVE_ESSENTIAL_FILES = mapOf(
            "steamclient64.dll" to "steamclient64.dll",
            "tier0_s64.dll" to "tier0_s64.dll",
            "vstdlib_s64.dll" to "vstdlib_s64.dll",
            "steamclient.dll" to "steamclient.dll",
            "tier0_s.dll" to "tier0_s.dll",
            "vstdlib_s.dll" to "vstdlib_s.dll",
            "steam.dll" to "Steam.dll",
            "steam.signatures" to "steam.signatures",
            "crashhandler64.dll" to "crashhandler64.dll",
            "crashhandler.dll" to "crashhandler.dll",
        )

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
                    if (n <= 0) break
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
                    if (n <= 0) break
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
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().toHex()
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
