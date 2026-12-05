package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.KeyValue
import org.json.JSONObject
import java.io.File

/**
 * Persistent on-disk cache for Steam PICS AppInfo VDF trees keyed by `appId` and `changeNumber`.
 *
 * Avoids re-fetching hundreds of PICS AppInfo blobs across Android process kills for large Steam
 * libraries while supporting incremental invalidation when `changeNumber` advances.
 */
class SteamPicsCache(private val cacheDir: File) {
    private val lock = Any()
    private val indexFile = File(cacheDir, "pics_index.json")
    private val index = LinkedHashMap<Int, Int>() // appId -> changeNumber

    init {
        loadIndex()
    }

    fun get(appId: Int): Pair<Int, KeyValue>? = synchronized(lock) {
        val changeNumber = index[appId] ?: return null
        val vdfFile = vdfFileFor(appId)
        if (!vdfFile.isFile) {
            index.remove(appId)
            return null
        }
        val kv = runCatching { KeyValue.loadAsText(vdfFile.absolutePath) }.getOrNull() ?: return null
        changeNumber to kv
    }

    fun putAll(entries: Map<Int, Pair<Int, KeyValue>>) = synchronized(lock) {
        if (entries.isEmpty()) return
        cacheDir.mkdirs()
        var indexDirty = false
        for ((appId, pair) in entries) {
            val (changeNumber, kv) = pair
            val target = vdfFileFor(appId)
            val tmp = File(cacheDir, "$appId.vdf.tmp")
            val wrote = runCatching {
                kv.saveToFile(tmp, false)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }.isSuccess
            if (wrote) {
                index[appId] = changeNumber
                indexDirty = true
            } else {
                tmp.delete()
            }
        }
        if (indexDirty) saveIndexLocked()
    }

    fun cachedChangeNumbers(): Map<Int, Int> = synchronized(lock) { LinkedHashMap(index) }

    fun clear() = synchronized(lock) {
        index.clear()
        if (cacheDir.exists()) {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun vdfFileFor(appId: Int): File = File(cacheDir, "$appId.vdf")

    private fun loadIndex() {
        if (!indexFile.isFile) return
        runCatching {
            val obj = JSONObject(indexFile.readText(Charsets.UTF_8))
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val appId = key.toIntOrNull() ?: continue
                val cn = obj.optInt(key, -1)
                if (cn >= 0) index[appId] = cn
            }
        }
    }

    private fun saveIndexLocked() {
        cacheDir.mkdirs()
        val obj = JSONObject()
        for ((appId, cn) in index) {
            obj.put(appId.toString(), cn)
        }
        val tmp = File(cacheDir, "pics_index.json.tmp")
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(obj.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
