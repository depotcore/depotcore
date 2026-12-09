package io.github.depotcore.launch.offline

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

/**
 * Downloads, verifies (pinned SHA-256), and provisions the offline ColdClientLoader runtime pack
 * into Amphora's persistent per-plugin `runtimeDir` via [FileBroker].
 *
 * Mirror URLs, pinned digests, and the extracted file allowlist are driven by [OfflineRuntimePack]
 * (loaded by default from `assets/depotcore-offline-runtimes.json`).
 */
class ColdClientProvisioner(private val cacheRoot: File, val pack: OfflineRuntimePack) {
    constructor(
        context: Context,
        pack: OfflineRuntimePack = OfflineRuntimeManifest.loadDefault(context.applicationContext).coldClient,
    ) : this(File(context.applicationContext.cacheDir, "offline-runtime-dl"), pack)

    private val lock = Any()

    /** Ensures `runtimeDir/<dirName>/` holds the verified ColdClientLoader runtime pack. */
    fun ensureInstalled(runtimeDir: FileBroker) = synchronized(lock) {
        if (isReady(runtimeDir)) return@synchronized
        Log.i(TAG, "Provisioning ${pack.id} (${pack.tag}) into runtimeDir...")
        cacheRoot.mkdirs()
        val archive = File(cacheRoot, "${pack.id}-${pack.tag}.7z")
        try {
            downloadFromMirrors(pack.urls, archive, pack.archiveSha256)
            extractAllowlisted7z(archive, runtimeDir)
            writeText(runtimeDir, pack.stampRelPath, pack.stampValue)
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

    private fun isReady(runtimeDir: FileBroker): Boolean {
        if (readTextOrNull(runtimeDir, pack.stampRelPath)?.trim() != pack.stampValue) return false
        return pack.requiredFiles.all { rel -> runtimeDir.stat("${pack.dirName}/$rel") != null }
    }

    private fun extractAllowlisted7z(archive: File, runtimeDir: FileBroker) {
        var extractedCount = 0
        SevenZFile.Builder().setFile(archive).get().use { sevenZ ->
            while (true) {
                val entry = sevenZ.nextEntry ?: break
                if (entry.isDirectory) continue
                val normalized = entry.name.replace('\\', '/').trimStart('/')
                if (!normalized.startsWith(pack.extractPrefix)) continue
                val rel = normalized.removePrefix(pack.extractPrefix)
                if (rel !in pack.files) continue
                writeStream(runtimeDir, "${pack.dirName}/$rel", sevenZ.getInputStream(entry))
                extractedCount++
            }
        }
        if (extractedCount < pack.minExtractedFiles) {
            throw IOException("Incomplete ${pack.id} archive (extracted $extractedCount files)")
        }
    }

    companion object {
        private const val TAG = "ColdClientProv"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000

        private const val WRITE_TRUNCATE_MODE =
            ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_TRUNCATE

        /**
         * Downloads from the first mirror URL whose payload matches [expectedSha256].
         * Any mirror error or hash mismatch automatically falls back to the next URL.
         */
        internal fun downloadFromMirrors(urls: List<String>, dest: File, expectedSha256: String) {
            if (dest.isFile && sha256File(dest).equals(expectedSha256, ignoreCase = true)) {
                return
            }
            var lastError: IOException? = null
            for (url in urls) {
                try {
                    downloadWithSha256(url, dest, expectedSha256)
                    return
                } catch (e: IOException) {
                    Log.w(TAG, "Mirror failed ($url): ${e.message}")
                    lastError = e
                }
            }
            throw lastError ?: IOException("No mirror URLs configured")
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
                        setRequestProperty("User-Agent", "DepotCore-OfflineLaunch/0.3")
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
