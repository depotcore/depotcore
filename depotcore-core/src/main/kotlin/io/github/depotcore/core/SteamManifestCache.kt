package io.github.depotcore.core

import java.io.File

/** Raw serialized manifest payload keyed by `(depotId, manifestGid)`. */
data class CachedManifestBytes(val depotId: Int, val manifestGid: Long, val bytes: ByteArray)

/**
 * On-disk cache of raw serialized depot manifests keyed by `(depotId, manifestGid)`.
 *
 * Stores raw manifest bytes without coupling `:depotcore-core` to any specific manifest parser.
 * Callers decode and validate the returned [CachedManifestBytes] and call [remove] if a stored
 * entry is corrupt or fails decryption.
 */
class SteamManifestCache(private val cacheDir: File, private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val lock = Any()

    /** Loads raw cached manifest bytes, returning `null` if absent or empty. */
    fun load(depotId: Int, manifestGid: Long): CachedManifestBytes? = synchronized(lock) {
        val file = fileFor(depotId, manifestGid).takeIf { it.isFile }
            ?: legacySignedFileFor(depotId, manifestGid)?.takeIf { it.isFile }
            ?: return null
        val raw = runCatching { file.readBytes() }.getOrNull()
        if (raw == null || raw.isEmpty()) {
            file.delete()
            return null
        }
        CachedManifestBytes(depotId, manifestGid, raw)
    }

    /** Atomically persists [rawBytes] for [depotId]/[manifestGid]. */
    fun save(depotId: Int, manifestGid: Long, rawBytes: ByteArray): Boolean = synchronized(lock) {
        if (rawBytes.isEmpty()) return false
        cacheDir.mkdirs()
        val target = fileFor(depotId, manifestGid)
        val tmp = File(cacheDir, "${target.name}.${System.nanoTime()}.tmp")
        try {
            tmp.writeBytes(rawBytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            trimLocked()
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    /** Removes one entry, e.g. after validation or filename decryption fails. */
    fun remove(depotId: Int, manifestGid: Long) = synchronized(lock) {
        fileFor(depotId, manifestGid).delete()
        legacySignedFileFor(depotId, manifestGid)?.delete()
        Unit
    }

    /** Number of manifest files currently in the cache (test/diagnostic helper). */
    fun size(): Int = synchronized(lock) {
        cacheDir.listFiles { f -> f.isFile && f.name.endsWith(MANIFEST_SUFFIX) }?.size ?: 0
    }

    fun clear() = synchronized(lock) {
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    private fun fileFor(depotId: Int, manifestGid: Long): File =
        File(cacheDir, "$depotId$SEPARATOR${java.lang.Long.toUnsignedString(manifestGid)}$MANIFEST_SUFFIX")

    private fun legacySignedFileFor(depotId: Int, manifestGid: Long): File? = if (manifestGid < 0L) {
        File(cacheDir, "$depotId$SEPARATOR$manifestGid$MANIFEST_SUFFIX")
    } else {
        null
    }

    private fun trimLocked() {
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(MANIFEST_SUFFIX) } ?: return
        if (files.size <= maxEntries) return
        files.sortedBy { it.lastModified() }
            .take(files.size - maxEntries)
            .forEach { it.delete() }
    }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 128
        const val MANIFEST_SUFFIX = ".manifest"
        const val SEPARATOR = "_"
    }
}
