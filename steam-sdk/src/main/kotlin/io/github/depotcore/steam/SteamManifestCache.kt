package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.DepotManifest
import java.io.File

/**
 * On-disk cache of Steam depot manifests keyed by `(depotId, manifestGid)`.
 *
 * A manifest is self-contained: once these bytes exist locally no Manifest Request Code is
 * needed. MRC only authorizes the CDN fetch of the manifest; it is not part of the manifest
 * format, file-name decryption, or chunk decryption path.
 *
 * Entries are validated by the depot ID and manifest gid stored inside the serialized manifest,
 * so a stale or manually imported file can never be silently used for another depot.
 */
class SteamManifestCache(private val cacheDir: File, private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val lock = Any()

    /** Loads and validates a cached manifest, deleting corrupt or mismatched entries. */
    fun load(depotId: Int, manifestGid: Long): DepotManifest? = synchronized(lock) {
        val file = fileFor(depotId, manifestGid)
        if (!file.isFile) return null
        val manifest = runCatching { DepotManifest.loadFromFile(file.absolutePath) }.getOrNull()
        if (manifest == null || manifest.depotID != depotId || manifest.manifestGID != manifestGid) {
            file.delete()
            return null
        }
        manifest
    }

    /** Atomically persists [manifest] for [depotId]/[manifestGid]. */
    fun save(depotId: Int, manifestGid: Long, manifest: DepotManifest): Boolean = synchronized(lock) {
        cacheDir.mkdirs()
        val target = fileFor(depotId, manifestGid)
        val tmp = File(cacheDir, "${target.name}.${System.nanoTime()}.tmp")
        try {
            manifest.saveToFile(tmp.absolutePath)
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

    /** Removes one entry, e.g. after its encrypted names fail to decrypt with the current key. */
    fun remove(depotId: Int, manifestGid: Long) = synchronized(lock) {
        fileFor(depotId, manifestGid).delete()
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
        File(cacheDir, "$depotId${SEPARATOR}$manifestGid$MANIFEST_SUFFIX")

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
