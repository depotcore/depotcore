package io.github.depotcore.amphora

import build.amphora.plugin.InstallResult
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginError
import io.github.depotcore.core.ChunkCheckpointStore
import io.github.depotcore.core.FileChunkCheckpointStore
import io.github.depotcore.core.SteamBinaryArch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** Persisted snapshot of one Steam install task for crash/restart recovery (`attachInstall`). */
data class StoredSteamInstall(
    val callerUid: Int,
    val installId: String,
    val appId: Int,
    val sourceGameId: String,
    val variantId: String,
    val gameTitle: String,
    val buildToken: String,
    val installedToken: String?,
    val verify: Boolean,
    val locale: String,
    val allowMetered: Boolean,
    val expectedBytes: Long,
    val status: Int,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = expectedBytes,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val resultTargets: List<StoredLaunchTarget> = emptyList(),
    val resultSizeBytes: Long = 0L,
    val ownedDlcIds: Set<Int> = emptySet(),
    val errorCode: Int? = null,
    val errorUserMessage: String? = null,
    val errorDebugMessage: String? = null,
    val errorRetryable: Boolean = false,
) {
    val isTerminal: Boolean
        get() = status == InstallState.STATUS_DONE ||
            status == InstallState.STATUS_FAILED ||
            status == InstallState.STATUS_CANCELLED

    fun toInstallState(): InstallState = InstallState().apply {
        installId = this@StoredSteamInstall.installId
        status = this@StoredSteamInstall.status
        if (status == InstallState.STATUS_DONE) {
            result = InstallResult().apply {
                installId = this@StoredSteamInstall.installId
                sourceGameId = this@StoredSteamInstall.sourceGameId
                variantId = this@StoredSteamInstall.variantId
                buildToken = this@StoredSteamInstall.buildToken
                steamAppId = appId.toLong()
                sizeBytes = resultSizeBytes
                launchTargets = resultTargets.map { it.toParcelable() }
            }
        }
        if (status == InstallState.STATUS_FAILED && errorCode != null) {
            error = PluginError().apply {
                code = errorCode
                userMessage = errorUserMessage.orEmpty()
                debugMessage = errorDebugMessage
                retryable = errorRetryable
            }
        }
    }
}

data class StoredLaunchTarget(
    val exeRelPath: String,
    val workingDirRel: String?,
    val args: List<String>,
    val label: String,
    val primary: Boolean,
    val binaryArch: SteamBinaryArch? = null,
) {
    fun toParcelable(): LaunchTargetSpec = LaunchTargetSpec().apply {
        exeRelPath = this@StoredLaunchTarget.exeRelPath
        workingDirRel = this@StoredLaunchTarget.workingDirRel
        args = this@StoredLaunchTarget.args.toTypedArray()
        label = this@StoredLaunchTarget.label
        primary = this@StoredLaunchTarget.primary
    }

    companion object {
        fun from(spec: LaunchTargetSpec): StoredLaunchTarget = StoredLaunchTarget(
            exeRelPath = spec.exeRelPath.orEmpty(),
            workingDirRel = spec.workingDirRel,
            args = spec.args?.toList().orEmpty(),
            label = spec.label.orEmpty(),
            primary = spec.primary,
        )
    }
}

/**
 * Atomic on-disk store for install records (`installs.json`) and per-task chunk resume checkpoints
 * (`chunks/<installId>.json`). Isolated by `(callerUid, installId)`.
 */
class SteamInstallStore(
    private val file: File,
    chunkStateDir: File = File(file.parentFile ?: File("."), "chunks"),
    private val manifestFilesDir: File = File(file.parentFile ?: File("."), "manifest_files"),
) : ChunkCheckpointStore by FileChunkCheckpointStore(chunkStateDir) {
    private val lock = Any()
    private val records = LinkedHashMap<Pair<Int, String>, StoredSteamInstall>()

    init {
        loadFromDisk()
    }

    fun get(callerUid: Int, installId: String): StoredSteamInstall? = synchronized(lock) {
        records[callerUid to installId]
    }

    fun put(record: StoredSteamInstall) = synchronized(lock) {
        records[record.callerUid to record.installId] = record
        saveToDiskLocked()
    }

    fun remove(callerUid: Int, installId: String): Boolean = synchronized(lock) {
        val removedRec = records.remove(callerUid to installId)
        val removed = removedRec != null
        if (removed) {
            saveToDiskLocked()
            val appId = removedRec!!.appId
            if (records.values.none {
                    it.callerUid == callerUid && it.appId == appId &&
                        it.status == InstallState.STATUS_DONE
                }
            ) {
                manifestFileFor(callerUid, appId).delete()
            }
        }
        clearChunkState(installId)
        removed
    }

    /** Loads previously installed Steam manifest files grouped by `depotId` for obsolete-file cleanup. */
    fun loadInstalledFilesByDepot(callerUid: Int, appId: Int): Map<Int, Set<String>> = synchronized(lock) {
        val target = manifestFileFor(callerUid, appId)
        if (!target.isFile) return@synchronized emptyMap()
        val out = LinkedHashMap<Int, LinkedHashSet<String>>()
        runCatching {
            target.forEachLine(Charsets.UTF_8) { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab + 1 >= line.length) return@forEachLine
                val depotId = line.substring(0, tab).toIntOrNull() ?: return@forEachLine
                val relPath = line.substring(tab + 1)
                if (relPath.isNotEmpty()) {
                    out.getOrPut(depotId) { LinkedHashSet() }.add(relPath)
                }
            }
        }
        out
    }

    /** Persists the current Steam manifest file set per `depotId` atomically outside `installs.json`. */
    fun saveInstalledFilesByDepot(callerUid: Int, appId: Int, filesByDepot: Map<Int, Set<String>>) =
        synchronized(lock) {
            if (filesByDepot.isEmpty()) return@synchronized
            val content = buildString {
                for ((depotId, files) in filesByDepot.entries.sortedBy { it.key }) {
                    for (path in files) {
                        append(depotId).append('\t').append(path).append('\n')
                    }
                }
            }
            writeAtomically(manifestFileFor(callerUid, appId), content)
        }

    private fun manifestFileFor(callerUid: Int, appId: Int): File = File(manifestFilesDir, "${callerUid}_$appId.tsv")

    /**
     * Looks up the persisted [SteamBinaryArch] for the most recent completed install of
     * `(callerUid, appId)`, matching [exeRelPath] when supplied or falling back to the primary target.
     */
    fun findBinaryArch(callerUid: Int, appId: Int, exeRelPath: String? = null): SteamBinaryArch? = synchronized(lock) {
        val normExe = exeRelPath?.replace('\\', '/')?.trimStart('/')?.lowercase(Locale.ROOT).orEmpty()
        val matching = records.values.reversed().filter {
            it.callerUid == callerUid &&
                it.appId == appId &&
                it.status == InstallState.STATUS_DONE &&
                it.resultTargets.isNotEmpty()
        }
        for (rec in matching) {
            if (normExe.isNotEmpty()) {
                rec.resultTargets.firstOrNull {
                    it.exeRelPath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT) == normExe
                }?.binaryArch?.let { return@synchronized it }
            }
            rec.resultTargets.firstOrNull { it.primary }?.binaryArch?.let { return@synchronized it }
            rec.resultTargets.firstNotNullOfOrNull { it.binaryArch }?.let { return@synchronized it }
        }
        null
    }

    /**
     * Looks up the persisted entitled/installed DLC app IDs for the most recent completed install of
     * `(callerUid, appId)`, enabling offline launch preparation after process restarts.
     */
    fun findOwnedDlcIds(callerUid: Int, appId: Int): Set<Int> = synchronized(lock) {
        val latest = records.values.reversed().firstOrNull {
            it.callerUid == callerUid &&
                it.appId == appId &&
                it.status == InstallState.STATUS_DONE
        }
        latest?.ownedDlcIds.orEmpty()
    }

    private fun loadFromDisk() {
        if (!file.isFile) return
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rec = fromJson(o) ?: continue
                records[rec.callerUid to rec.installId] = rec
            }
        }
    }

    private fun saveToDiskLocked() {
        val arr = JSONArray()
        for (rec in records.values) {
            arr.put(toJson(rec))
        }
        writeAtomically(file, arr.toString())
    }

    private fun writeAtomically(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun toJson(r: StoredSteamInstall): JSONObject = JSONObject().apply {
        put("callerUid", r.callerUid)
        put("installId", r.installId)
        put("appId", r.appId)
        put("sourceGameId", r.sourceGameId)
        put("variantId", r.variantId)
        put("gameTitle", r.gameTitle)
        put("buildToken", r.buildToken)
        r.installedToken?.let { put("installedToken", it) }
        put("verify", r.verify)
        put("locale", r.locale)
        put("allowMetered", r.allowMetered)
        put("expectedBytes", r.expectedBytes)
        put("status", r.status)
        put("bytesDone", r.bytesDone)
        put("bytesTotal", r.bytesTotal)
        put("filesDone", r.filesDone)
        put("filesTotal", r.filesTotal)
        put("resultSizeBytes", r.resultSizeBytes)
        val targets = JSONArray()
        for (t in r.resultTargets) {
            targets.put(
                JSONObject().apply {
                    put("exeRelPath", t.exeRelPath)
                    t.workingDirRel?.let { put("workingDirRel", it) }
                    val argArr = JSONArray()
                    t.args.forEach { argArr.put(it) }
                    put("args", argArr)
                    put("label", t.label)
                    put("primary", t.primary)
                    t.binaryArch?.let { put("binaryArch", it.wireName) }
                },
            )
        }
        put("resultTargets", targets)
        if (r.ownedDlcIds.isNotEmpty()) {
            val dlcArr = JSONArray()
            r.ownedDlcIds.filter { it > 0 }.sorted().forEach { dlcArr.put(it) }
            put("ownedDlcIds", dlcArr)
        }
        r.errorCode?.let { put("errorCode", it) }
        r.errorUserMessage?.let { put("errorUserMessage", it) }
        r.errorDebugMessage?.let { put("errorDebugMessage", it) }
        put("errorRetryable", r.errorRetryable)
    }

    private fun fromJson(o: JSONObject): StoredSteamInstall? {
        val installId = o.optString("installId", "")
        val sourceGameId = o.optString("sourceGameId", "")
        if (installId.isEmpty() || sourceGameId.isEmpty()) return null
        val targetArr = o.optJSONArray("resultTargets")
        val targets = ArrayList<StoredLaunchTarget>()
        if (targetArr != null) {
            for (i in 0 until targetArr.length()) {
                val t = targetArr.optJSONObject(i) ?: continue
                val argsArr = t.optJSONArray("args")
                val args = ArrayList<String>()
                if (argsArr != null) {
                    for (j in 0 until argsArr.length()) args += argsArr.optString(j)
                }
                targets += StoredLaunchTarget(
                    exeRelPath = t.optString("exeRelPath", ""),
                    workingDirRel = t.optString("workingDirRel", "").takeIf { it.isNotEmpty() },
                    args = args,
                    label = t.optString("label", ""),
                    primary = t.optBoolean("primary", false),
                    binaryArch = SteamBinaryArch.fromWireName(t.optString("binaryArch", "")),
                )
            }
        }
        val dlcArr = o.optJSONArray("ownedDlcIds")
        val ownedDlcIds = LinkedHashSet<Int>()
        if (dlcArr != null) {
            for (i in 0 until dlcArr.length()) {
                val id = dlcArr.optInt(i, 0)
                if (id > 0) ownedDlcIds += id
            }
        }
        return StoredSteamInstall(
            callerUid = o.optInt("callerUid", -1),
            installId = installId,
            appId = o.optInt("appId", 0),
            sourceGameId = sourceGameId,
            variantId = o.optString("variantId", "public"),
            gameTitle = o.optString("gameTitle", sourceGameId),
            buildToken = o.optString("buildToken", ""),
            installedToken = o.optString("installedToken", "").takeIf { it.isNotEmpty() },
            verify = o.optBoolean("verify", false),
            locale = o.optString("locale", "en-US"),
            allowMetered = o.optBoolean("allowMetered", false),
            expectedBytes = o.optLong("expectedBytes", 0L),
            status = o.optInt("status", InstallState.STATUS_QUEUED),
            bytesDone = o.optLong("bytesDone", 0L),
            bytesTotal = o.optLong("bytesTotal", 0L),
            filesDone = o.optInt("filesDone", 0),
            filesTotal = o.optInt("filesTotal", 0),
            resultTargets = targets,
            resultSizeBytes = o.optLong("resultSizeBytes", 0L),
            ownedDlcIds = ownedDlcIds,
            errorCode = if (o.has("errorCode")) o.optInt("errorCode") else null,
            errorUserMessage = o.optString("errorUserMessage", "").takeIf { it.isNotEmpty() },
            errorDebugMessage = o.optString("errorDebugMessage", "").takeIf { it.isNotEmpty() },
            errorRetryable = o.optBoolean("errorRetryable", false),
        )
    }
}
