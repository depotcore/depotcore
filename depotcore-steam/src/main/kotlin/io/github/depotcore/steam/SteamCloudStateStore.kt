package io.github.depotcore.steam

import io.github.depotcore.core.CloudSyncState
import io.github.depotcore.core.CloudTrackedEntry
import io.github.depotcore.core.SteamCloudPathMapper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Atomic on-disk store for per-(account, app) Steam Cloud sync baselines (`cloud-state/<steamId64>_<appId>.json`).
 *
 * Keying by both `steamId64` and `appId` ensures switching Steam accounts never mixes baselines.
 */
class SteamCloudStateStore(private val dir: File) {
    private val lock = Any()

    fun load(steamId64: Long, appId: Int): CloudSyncState? = synchronized(lock) {
        val file = stateFile(steamId64, appId)
        if (!file.isFile) return null
        return runCatching { parse(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun save(state: CloudSyncState) = synchronized(lock) {
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Cannot create cloud-state directory: $dir")
        }
        val target = stateFile(state.steamId64, state.appId)
        val tmp = File(dir, "${target.name}.tmp")
        tmp.writeText(serialize(state), Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    fun markPendingUpload(steamId64: Long, appId: Int, pending: Boolean) = synchronized(lock) {
        val existing = load(steamId64, appId)
        if (existing != null) {
            if (existing.pendingUpload != pending) {
                save(existing.copy(pendingUpload = pending))
            }
        } else if (pending) {
            save(CloudSyncState(appId = appId, steamId64 = steamId64, lastChangeNumber = 0L, pendingUpload = true))
        }
    }

    fun clearAll() = synchronized(lock) {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun stateFile(steamId64: Long, appId: Int): File = File(dir, "${steamId64}_$appId.json")

    internal companion object {
        private const val SCHEMA_VERSION = 1

        fun serialize(state: CloudSyncState): String {
            val root = JSONObject()
            root.put("schema", SCHEMA_VERSION)
            root.put("appId", state.appId)
            root.put("steamId64", state.steamId64)
            root.put("lastChangeNumber", state.lastChangeNumber)
            root.put("pendingUpload", state.pendingUpload)
            val entriesArr = JSONArray()
            for (entry in state.entries.values.sortedBy { it.cloudPath.lowercase(Locale.ROOT) }) {
                entriesArr.put(
                    JSONObject().apply {
                        put("cloudPath", entry.cloudPath)
                        put("brokerRelPath", entry.brokerRelPath)
                        put("sha1Hex", entry.sha1Hex)
                        put("size", entry.size)
                        put("mtimeMs", entry.mtimeMs)
                        put("remoteTimestampSec", entry.remoteTimestampSec)
                    },
                )
            }
            root.put("entries", entriesArr)
            return root.toString(2)
        }

        fun parse(raw: String): CloudSyncState {
            val root = JSONObject(raw)
            val appId = root.getInt("appId")
            val steamId64 = root.getLong("steamId64")
            val lastCn = root.optLong("lastChangeNumber", 0L)
            val pending = root.optBoolean("pendingUpload", false)
            val entries = LinkedHashMap<String, CloudTrackedEntry>()
            val arr = root.optJSONArray("entries")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val cloudPath = obj.optString("cloudPath", "").takeIf { it.isNotEmpty() } ?: continue
                    val brokerRelPath = obj.optString("brokerRelPath", "").takeIf { it.isNotEmpty() } ?: continue
                    val sha1 = obj.optString("sha1Hex", "").takeIf { it.length == 40 } ?: continue
                    val entry = CloudTrackedEntry(
                        cloudPath = cloudPath,
                        brokerRelPath = brokerRelPath,
                        sha1Hex = sha1,
                        size = obj.optLong("size", 0L).coerceAtLeast(0L),
                        mtimeMs = obj.optLong("mtimeMs", 0L).coerceAtLeast(0L),
                        remoteTimestampSec = obj.optLong("remoteTimestampSec", 0L).coerceAtLeast(0L),
                    )
                    entries[SteamCloudPathMapper.normalizeKey(cloudPath, steamId64)] = entry
                }
            }
            return CloudSyncState(
                appId = appId,
                steamId64 = steamId64,
                lastChangeNumber = lastCn,
                pendingUpload = pending,
                entries = entries,
            )
        }
    }
}
