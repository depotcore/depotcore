package io.github.depotcore.steam

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Persistence contract for chunk-level resume bitmaps (`relPath -> completed chunk hex IDs`). */
interface ChunkCheckpointStore {
    fun loadCompletedChunks(taskId: String): MutableMap<String, MutableSet<String>>
    fun saveCompletedChunks(taskId: String, completed: Map<String, Set<String>>)
    fun clearChunkState(taskId: String)
}

/** Atomic JSON file implementation of [ChunkCheckpointStore] under [chunkStateDir]. */
class FileChunkCheckpointStore(private val chunkStateDir: File) : ChunkCheckpointStore {
    private val lock = Any()

    override fun loadCompletedChunks(taskId: String): MutableMap<String, MutableSet<String>> = synchronized(lock) {
        val stateFile = chunkFileFor(taskId)
        if (!stateFile.isFile) return LinkedHashMap()
        val result = LinkedHashMap<String, MutableSet<String>>()
        runCatching {
            val root = JSONObject(stateFile.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                val arr = root.optJSONArray(path) ?: continue
                val set = LinkedHashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotEmpty() }?.let { set += it }
                }
                result[path] = set
            }
        }
        result
    }

    override fun saveCompletedChunks(taskId: String, completed: Map<String, Set<String>>) = synchronized(lock) {
        chunkStateDir.mkdirs()
        val root = JSONObject()
        for ((path, chunks) in completed) {
            val arr = JSONArray()
            for (c in chunks) arr.put(c)
            root.put(path, arr)
        }
        val target = chunkFileFor(taskId)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(root.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    override fun clearChunkState(taskId: String) = synchronized(lock) {
        val f = chunkFileFor(taskId)
        if (f.exists()) f.delete()
        val tmp = File(f.parentFile, "${f.name}.tmp")
        if (tmp.exists()) tmp.delete()
    }

    private fun chunkFileFor(taskId: String): File {
        val safe = taskId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(chunkStateDir, "$safe.json")
    }
}
