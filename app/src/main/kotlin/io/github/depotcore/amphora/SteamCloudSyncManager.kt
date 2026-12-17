package io.github.depotcore.amphora

import android.os.ParcelFileDescriptor
import android.util.Log
import build.amphora.plugin.CloudSaveRoots
import build.amphora.plugin.FileBroker
import build.amphora.plugin.FileStat
import build.amphora.plugin.PluginContract
import build.amphora.plugin.SyncConflictItem
import build.amphora.plugin.SyncDirection
import build.amphora.plugin.SyncPhase
import build.amphora.plugin.SyncProgress
import build.amphora.plugin.SyncRequest
import build.amphora.plugin.SyncResolution
import build.amphora.plugin.SyncResult
import build.amphora.plugin.SyncSideSummary
import build.amphora.plugin.SyncStatus
import io.github.depotcore.core.CloudLocalFile
import io.github.depotcore.core.CloudPlanStatus
import io.github.depotcore.core.CloudSyncDirection
import io.github.depotcore.core.CloudSyncPlanner
import io.github.depotcore.core.CloudSyncResolution
import io.github.depotcore.core.CloudSyncState
import io.github.depotcore.core.CloudTrackedEntry
import io.github.depotcore.core.ResolvedCloudScanRule
import io.github.depotcore.core.SteamCloudPathMapper
import io.github.depotcore.core.SteamErrorCode
import io.github.depotcore.core.SteamException
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.launch.offline.OfflineSteamIdentity
import io.github.depotcore.steam.CloudSyncCancelledException
import io.github.depotcore.steam.CloudUploadPayload
import io.github.depotcore.steam.CredentialVault
import io.github.depotcore.steam.JavaSteamCloudTransport
import io.github.depotcore.steam.SteamCatalogRepository
import io.github.depotcore.steam.SteamCloudStateStore
import io.github.depotcore.steam.SteamCloudTransport
import io.github.depotcore.steam.SteamSessionManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** Narrow file I/O seam over [FileBroker] so JVM unit tests do not need real Linux FDs. */
internal interface CloudSaveAccess {
    fun stat(relPath: String): FileStat?

    fun listAll(relPath: String): List<FileStat>

    fun readBytes(relPath: String): ByteArray

    fun hashAndSize(relPath: String): Pair<String, Long>

    fun writeAtomically(relPath: String, data: ByteArray)

    fun delete(relPath: String): Boolean
}

internal class BrokerCloudSaveAccess(private val broker: FileBroker) : CloudSaveAccess {
    override fun stat(relPath: String): FileStat? = broker.stat(relPath)

    override fun listAll(relPath: String): List<FileStat> = broker.listAll(relPath)

    override fun readBytes(relPath: String): ByteArray = ParcelFileDescriptor.AutoCloseInputStream(
        broker.open(relPath, ParcelFileDescriptor.MODE_READ_ONLY),
    ).use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(IO_BUF_BYTES)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_SINGLE_SAVE_BYTES) {
                throw IOException("Save file exceeds ${MAX_SINGLE_SAVE_BYTES / (1024 * 1024)} MiB cap: $relPath")
            }
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }

    override fun hashAndSize(relPath: String): Pair<String, Long> = ParcelFileDescriptor.AutoCloseInputStream(
        broker.open(relPath, ParcelFileDescriptor.MODE_READ_ONLY),
    ).use { input ->
        val sha = MessageDigest.getInstance("SHA-1")
        val buf = ByteArray(IO_BUF_BYTES)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            sha.update(buf, 0, n)
            total += n
        }
        JavaSteamCloudTransport.toHex(sha.digest()) to total
    }

    override fun writeAtomically(relPath: String, data: ByteArray) {
        val part = "$relPath$PART_SUFFIX"
        var ok = false
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(broker.open(part, WRITE_TRUNCATE)).use { out ->
                out.write(data)
                out.flush()
            }
            if (!broker.rename(part, relPath)) {
                throw IOException("Failed to atomically replace $relPath")
            }
            ok = true
        } finally {
            if (!ok) runCatching { broker.delete(part, recursive = false) }
        }
    }

    override fun delete(relPath: String): Boolean = runCatching {
        broker.delete(relPath, recursive = false)
    }.getOrDefault(false)

    companion object {
        private const val IO_BUF_BYTES = 64 * 1024
        private const val PART_SUFFIX = ".amphora-sync.part"
        private const val MAX_SINGLE_SAVE_BYTES = 256L * 1024L * 1024L
        private const val WRITE_TRUNCATE =
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_TRUNCATE
    }
}

/**
 * Orchestrates stateless Steam Cloud synchronization for `SteamPluginService.onSyncSaves`
 * (19-CLOUD-SYNC-DESIGN §3-§6).
 *
 * Covers both Auto-Cloud (`ufs.savefiles`) and `ISteamRemoteStorage` (`root = 0`) across all three
 * runtime modes (`ONLINE_DOCKHOST`, `OFFLINE_COLDCLIENT`, `DIRECT`).
 */
internal class SteamCloudSyncManager(
    private val vault: CredentialVault,
    private val prefs: SteamRuntimePrefs,
    private val transport: SteamCloudTransport,
    private val stateStore: SteamCloudStateStore,
    private val lookupGame: (appId: Int, locale: String) -> SteamGameRecord?,
    private val machineNameProvider: () -> String = { SteamSessionManager.safeDeviceName("Amphora") },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun sync(req: SyncRequest, saves: FileBroker, progress: SyncProgress): SyncResult = sync(
        req = req,
        access = BrokerCloudSaveAccess(saves),
        reportProgress = { phase, doneFiles, totalFiles, doneBytes, totalBytes, file ->
            progress.report(phase, doneFiles, totalFiles, doneBytes, totalBytes, file)
        },
        isCancelled = { progress.isCancelled },
    )

    internal fun sync(
        req: SyncRequest,
        access: CloudSaveAccess,
        reportProgress: (
            phase: Int,
            doneFiles: Int,
            totalFiles: Int,
            doneBytes: Long,
            totalBytes: Long,
            currentFile: String?,
        ) -> Unit,
        isCancelled: () -> Boolean,
    ): SyncResult {
        val appId = req.sourceGameId?.toIntOrNull()?.takeIf { it > 0 }
            ?: return result(SyncStatus.SKIPPED_UNSUPPORTED, "Invalid Steam AppID")
        val direction = mapDirection(req.direction)
        val resolution = mapResolution(req.resolution)

        val creds = vault.load()
        if (creds == null || !OfflineSteamIdentity.isValidSteamId64(creds.steamId64)) {
            return result(SyncStatus.SKIPPED_OFFLINE, "Sign in to Steam to sync cloud saves")
        }

        // Invariant I5: never sync when offline mode uses a custom SteamID differing from the signed-in account.
        if (prefs.hasOfflineSteamIdMismatch(creds.steamId64)) {
            return result(
                SyncStatus.SKIPPED_UNSUPPORTED,
                "Custom offline SteamID differs from signed-in account; cloud sync paused to prevent save mismatch",
            )
        }

        if (isCancelled()) return result(SyncStatus.SKIPPED_CANCELLED)
        reportProgress(SyncPhase.CHECKING, 0, 0, 0L, 0L, null)

        val locale = req.locale?.takeIf { it.isNotBlank() } ?: Locale.getDefault().toLanguageTag()
        val game = lookupGame(appId, locale)

        val steam3Id = OfflineSteamIdentity.toSteam3AccountId(creds.steamId64)
        val remoteStorageDir = when (prefs.mode) {
            SteamRuntimeMode.ONLINE_DOCKHOST ->
                "${CloudSaveRoots.RUNTIME}/valve-steam/userdata/$steam3Id/$appId/remote"
            SteamRuntimeMode.OFFLINE_COLDCLIENT ->
                "${CloudSaveRoots.APPDATA_ROAMING}/GSE Saves/$appId/remote"
            SteamRuntimeMode.DIRECT -> null
        }
        val dockhostRemoteCacheVdf =
            if (prefs.mode == SteamRuntimeMode.ONLINE_DOCKHOST) {
                "${CloudSaveRoots.RUNTIME}/valve-steam/userdata/$steam3Id/$appId/remotecache.vdf"
            } else {
                null
            }

        val mapper = SteamCloudPathMapper(
            steamId64 = creds.steamId64,
            saveRules = game?.cloudSavePaths.orEmpty(),
            rootOverrides = game?.cloudRootOverrides.orEmpty(),
            remoteStorageBrokerDir = remoteStorageDir,
        )

        val remote = try {
            transport.getAppFileChangelist(appId)
        } catch (_: CloudSyncCancelledException) {
            return result(SyncStatus.SKIPPED_CANCELLED)
        } catch (e: SteamException) {
            return handleOfflineOrError(creds.steamId64, appId, direction, e)
        } catch (e: Exception) {
            return handleOfflineOrError(creds.steamId64, appId, direction, e)
        }

        if (isCancelled()) return result(SyncStatus.SKIPPED_CANCELLED)

        val base = stateStore.load(creds.steamId64, appId)
        val localFiles = try {
            scanLocalFiles(access, mapper, isCancelled)
        } catch (_: CloudSyncCancelledException) {
            return result(SyncStatus.SKIPPED_CANCELLED)
        } catch (e: Exception) {
            Log.w(TAG, "Local save scan failed for appId=$appId: ${e.message}")
            return result(SyncStatus.ERROR, e.message ?: "Failed to scan local saves")
        }

        val plan = CloudSyncPlanner.plan(
            base = base,
            localFiles = localFiles,
            remote = remote,
            mapper = mapper,
            direction = direction,
            resolution = resolution,
        )

        when (plan.status) {
            CloudPlanStatus.SKIPPED_UNSUPPORTED -> return result(SyncStatus.SKIPPED_UNSUPPORTED)

            CloudPlanStatus.UP_TO_DATE -> {
                if (plan.establishBaselineOnly) {
                    saveBaseline(creds.steamId64, appId, remote.currentChangeNumber, localFiles, remote, mapper)
                }
                return SyncResult().apply {
                    status = SyncStatus.UP_TO_DATE
                    syncedAtEpochMs = clock()
                }
            }

            CloudPlanStatus.CONFLICT -> {
                if (direction == CloudSyncDirection.UPLOAD && resolution == CloudSyncResolution.AUTO) {
                    stateStore.markPendingUpload(creds.steamId64, appId, pending = true)
                }
                return SyncResult().apply {
                    status = SyncStatus.CONFLICT
                    localSummary = plan.localSummary?.let { s ->
                        SyncSideSummary().apply {
                            fileCount = s.fileCount
                            totalBytes = s.totalBytes
                            latestMtimeMs = s.latestMtimeMs
                            deviceName = s.deviceName
                        }
                    }
                    remoteSummary = plan.remoteSummary?.let { s ->
                        SyncSideSummary().apply {
                            fileCount = s.fileCount
                            totalBytes = s.totalBytes
                            latestMtimeMs = s.latestMtimeMs
                            deviceName = s.deviceName
                        }
                    }
                    conflicts = plan.conflicts.take(PluginContract.MAX_SYNC_CONFLICT_ITEMS).map { diff ->
                        SyncConflictItem().apply {
                            relPath = diff.brokerRelPath
                            localBytes = diff.localBytes
                            localMtimeMs = diff.localMtimeMs
                            remoteBytes = diff.remoteBytes
                            remoteMtimeMs = diff.remoteMtimeMs
                        }
                    }
                }
            }

            CloudPlanStatus.EXECUTE -> Unit
        }

        // Metered network guard for large transfers (> 4 MiB) when caller disallowed metered transfers.
        val plannedBytes =
            plan.downloads.sumOf { it.remote.rawSize } + plan.uploads.sumOf { it.size }
        if (!req.allowMetered && plannedBytes > METERED_CAP_BYTES) {
            if (direction == CloudSyncDirection.UPLOAD) {
                stateStore.markPendingUpload(creds.steamId64, appId, pending = true)
                return result(SyncStatus.PENDING_UPLOAD, "Deferred large cloud upload on metered network")
            }
            return result(SyncStatus.SKIPPED_OFFLINE, "Skipped large cloud download on metered network")
        }

        var downloadedCount = 0
        var uploadedCount = 0
        var deletedCount = 0
        var bytesTransferred = 0L
        var finalChangeNumber = remote.currentChangeNumber
        var touchedDockhostRemote = false

        try {
            // 1. Pull phase (downloads + local deletes)
            if (plan.downloads.isNotEmpty() || plan.localDeletes.isNotEmpty()) {
                val totalDlFiles = plan.downloads.size
                val totalDlBytes = plan.downloads.sumOf { it.remote.rawSize }
                var doneDlBytes = 0L
                val downloadedBrokerPathsLower = HashSet<String>(plan.downloads.size)
                for (op in plan.downloads) {
                    if (isCancelled()) throw CloudSyncCancelledException()
                    reportProgress(
                        SyncPhase.DOWNLOADING,
                        downloadedCount,
                        totalDlFiles,
                        doneDlBytes,
                        totalDlBytes,
                        op.brokerRelPath.substringAfterLast('/'),
                    )
                    val raw = transport.downloadFile(
                        appId = appId,
                        cloudPath = op.remote.cloudPath,
                        expectedSha1Hex = op.remote.sha1Hex,
                        expectedRawSize = op.remote.rawSize,
                        isCancelled = isCancelled,
                    )
                    access.writeAtomically(op.brokerRelPath, raw)
                    downloadedBrokerPathsLower +=
                        op.brokerRelPath.replace('\\', '/').trim('/').lowercase(Locale.ROOT)
                    if (remoteStorageDir != null &&
                        prefs.mode == SteamRuntimeMode.ONLINE_DOCKHOST &&
                        op.brokerRelPath.startsWith("$remoteStorageDir/", ignoreCase = true)
                    ) {
                        touchedDockhostRemote = true
                    }
                    downloadedCount++
                    doneDlBytes += raw.size.toLong()
                    bytesTransferred += raw.size.toLong()
                    reportProgress(
                        SyncPhase.DOWNLOADING,
                        downloadedCount,
                        totalDlFiles,
                        doneDlBytes,
                        totalDlBytes,
                        op.brokerRelPath.substringAfterLast('/'),
                    )
                }
                for (delRel in plan.localDeletes) {
                    if (isCancelled()) throw CloudSyncCancelledException()
                    val delNorm = delRel.replace('\\', '/').trim('/').lowercase(Locale.ROOT)
                    if (delNorm in downloadedBrokerPathsLower) {
                        Log.w(TAG, "Skipping local delete for freshly downloaded save: $delRel")
                        continue
                    }
                    if (access.delete(delRel)) {
                        deletedCount++
                        if (remoteStorageDir != null &&
                            prefs.mode == SteamRuntimeMode.ONLINE_DOCKHOST &&
                            delRel.startsWith("$remoteStorageDir/", ignoreCase = true)
                        ) {
                            touchedDockhostRemote = true
                        }
                    }
                }
                if (touchedDockhostRemote && dockhostRemoteCacheVdf != null) {
                    // Clear stale remotecache.vdf so steamclient64.dll re-indexes the freshly downloaded remote/ files.
                    access.delete(dockhostRemoteCacheVdf)
                }
            }

            // 2. Push phase (uploads + remote deletes via Valve Batch API)
            if (plan.uploads.isNotEmpty() || plan.remoteDeletes.isNotEmpty()) {
                val quota = transport.getAppQuota(appId) ?: game?.cloudQuota
                if (quota != null) {
                    val projectedFiles = localFiles.size
                    val projectedBytes = localFiles.sumOf { it.size }
                    if (quota.maxNumFiles > 0 && projectedFiles > quota.maxNumFiles) {
                        stateStore.markPendingUpload(creds.steamId64, appId, pending = true)
                        return result(
                            SyncStatus.ERROR,
                            "Steam Cloud file limit exceeded ($projectedFiles / ${quota.maxNumFiles})",
                        )
                    }
                    if (quota.maxBytes > 0L && projectedBytes > quota.maxBytes) {
                        stateStore.markPendingUpload(creds.steamId64, appId, pending = true)
                        return result(
                            SyncStatus.ERROR,
                            "Steam Cloud storage quota exceeded (${projectedBytes / (1024 * 1024)} / ${quota.maxBytes / (1024 * 1024)} MiB)",
                        )
                    }
                }

                val payloads = ArrayList<CloudUploadPayload>(plan.uploads.size)
                for (local in plan.uploads) {
                    if (isCancelled()) throw CloudSyncCancelledException()
                    val bytes = access.readBytes(local.brokerRelPath)
                    val sha = JavaSteamCloudTransport.sha1Hex(bytes)
                    payloads += CloudUploadPayload(
                        cloudPath = local.cloudPath,
                        brokerRelPath = local.brokerRelPath,
                        rawBytes = bytes,
                        rawSha1Hex = sha,
                        timestampSec = (local.mtimeMs / 1000L).coerceAtLeast(1L),
                    )
                }
                val batchRes = transport.uploadBatch(
                    appId = appId,
                    machineName = machineNameProvider(),
                    uploads = payloads,
                    deletes = plan.remoteDeletes,
                    isCancelled = isCancelled,
                    onFileProgress = { doneF, totalF, doneB, totalB, file ->
                        reportProgress(
                            SyncPhase.UPLOADING,
                            doneF,
                            totalF,
                            doneB,
                            totalB,
                            file?.substringAfterLast('/'),
                        )
                    },
                )
                uploadedCount += batchRes.uploadedCount
                deletedCount += batchRes.deletedCount
                bytesTransferred += batchRes.bytesUploaded
                if (batchRes.newChangeNumber > 0L) {
                    finalChangeNumber = batchRes.newChangeNumber
                }
            }

            // 3. Persist updated baseline cleanly.
            reportProgress(SyncPhase.COMMITTING, 0, 0, bytesTransferred, bytesTransferred, null)
            val refreshedLocal = scanLocalFiles(access, mapper) { false }
            saveBaseline(creds.steamId64, appId, finalChangeNumber, refreshedLocal, remote, mapper)
            return SyncResult().apply {
                status = SyncStatus.SYNCED
                downloadedFiles = downloadedCount
                uploadedFiles = uploadedCount
                deletedFiles = deletedCount
                this.bytesTransferred = bytesTransferred
                syncedAtEpochMs = clock()
            }
        } catch (_: CloudSyncCancelledException) {
            if (direction == CloudSyncDirection.UPLOAD) {
                stateStore.markPendingUpload(creds.steamId64, appId, pending = true)
            }
            return result(SyncStatus.SKIPPED_CANCELLED)
        } catch (e: SteamException) {
            return handleOfflineOrError(creds.steamId64, appId, direction, e)
        } catch (e: Exception) {
            return handleOfflineOrError(creds.steamId64, appId, direction, e)
        }
    }

    private fun scanLocalFiles(
        access: CloudSaveAccess,
        mapper: SteamCloudPathMapper,
        isCancelled: () -> Boolean,
    ): List<CloudLocalFile> {
        val seenByCloudKey = LinkedHashMap<String, CloudLocalFile>()
        for (rule in mapper.scanRules) {
            if (isCancelled()) throw CloudSyncCancelledException()
            val scanDir = rule.brokerScanDir
            val rootStat = access.stat(scanDir) ?: continue
            if (!rootStat.isDir) continue
            walkDir(access, mapper, scanDir, rule, isCancelled, seenByCloudKey)
        }
        return seenByCloudKey.values.toList()
    }

    private fun walkDir(
        access: CloudSaveAccess,
        mapper: SteamCloudPathMapper,
        dirPath: String,
        rule: ResolvedCloudScanRule,
        isCancelled: () -> Boolean,
        out: MutableMap<String, CloudLocalFile>,
    ) {
        val entries = access.listAll(dirPath)
        val regularFiles = ArrayList<Pair<FileStat, String>>()
        for (entry in entries) {
            if (isCancelled()) throw CloudSyncCancelledException()
            val rel = entry.relPath.orEmpty()
            if (rel.isEmpty()) continue
            val name = rel.substringAfterLast('/')
            if (entry.isDir) {
                if (rule.recursive && !name.equals(".amphora-cloud-conflict", ignoreCase = true)) {
                    walkDir(access, mapper, rel, rule, isCancelled, out)
                }
                continue
            }
            if (isScratchFile(name)) continue
            regularFiles += entry to name
        }

        val matchedStems = if (rule.siblings.isNotEmpty()) HashSet<String>() else null
        for ((entry, name) in regularFiles) {
            if (isCancelled()) throw CloudSyncCancelledException()
            if (!mapper.matchesPattern(name, rule.pattern)) continue
            matchedStems?.add(SteamCloudPathMapper.fileStemLower(name))
            recordLocalFile(access, mapper, entry, rule, out)
        }

        if (matchedStems != null && matchedStems.isNotEmpty()) {
            for ((entry, name) in regularFiles) {
                if (isCancelled()) throw CloudSyncCancelledException()
                if (!mapper.isSiblingOf(name, matchedStems, rule)) continue
                recordLocalFile(access, mapper, entry, rule, out)
            }
        }
    }

    private fun recordLocalFile(
        access: CloudSaveAccess,
        mapper: SteamCloudPathMapper,
        entry: FileStat,
        rule: ResolvedCloudScanRule,
        out: MutableMap<String, CloudLocalFile>,
    ) {
        val rel = entry.relPath.orEmpty()
        val cloudPath = mapper.brokerPathToCloudPath(rel, rule) ?: return
        val key = mapper.normalizeKey(cloudPath)
        if (key in out) return
        val (sha1, size) = access.hashAndSize(rel)
        out[key] = CloudLocalFile(
            cloudPath = cloudPath,
            brokerRelPath = rel,
            sha1Hex = sha1,
            size = size,
            mtimeMs = entry.mtimeMs.coerceAtLeast(0L),
        )
    }

    private fun isScratchFile(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".part") || lower.endsWith(".tmp") || lower == "steam_autocloud.vdf"
    }

    private fun saveBaseline(
        steamId64: Long,
        appId: Int,
        changeNumber: Long,
        localFiles: List<CloudLocalFile>,
        remote: io.github.depotcore.core.CloudRemoteChangelist,
        mapper: SteamCloudPathMapper,
    ) {
        val remoteTsByKey = HashMap<String, Long>(remote.files.size)
        for (rf in remote.files) {
            val k = mapper.normalizeKey(rf.cloudPath)
            val prev = remoteTsByKey[k]
            if (prev == null || rf.timestampSec > prev) {
                remoteTsByKey[k] = rf.timestampSec
            }
        }
        val entries = LinkedHashMap<String, CloudTrackedEntry>(localFiles.size)
        for (lf in localFiles) {
            val key = mapper.normalizeKey(lf.cloudPath)
            entries[key] = CloudTrackedEntry(
                cloudPath = lf.cloudPath,
                brokerRelPath = lf.brokerRelPath,
                sha1Hex = lf.sha1Hex,
                size = lf.size,
                mtimeMs = lf.mtimeMs,
                remoteTimestampSec = remoteTsByKey[key] ?: (lf.mtimeMs / 1000L),
            )
        }
        stateStore.save(
            CloudSyncState(
                appId = appId,
                steamId64 = steamId64,
                lastChangeNumber = changeNumber,
                pendingUpload = false,
                entries = entries,
            ),
        )
    }

    private fun handleOfflineOrError(
        steamId64: Long,
        appId: Int,
        direction: CloudSyncDirection,
        err: Throwable,
    ): SyncResult {
        val isOfflineLike =
            (
                err is SteamException &&
                    (err.code == SteamErrorCode.NETWORK || err.code == SteamErrorCode.AUTH_REQUIRED)
                ) ||
                err is IOException
        if (isOfflineLike) {
            if (direction == CloudSyncDirection.UPLOAD) {
                stateStore.markPendingUpload(steamId64, appId, pending = true)
                return result(SyncStatus.PENDING_UPLOAD, err.message)
            }
            return result(SyncStatus.SKIPPED_OFFLINE, err.message)
        }
        Log.w(TAG, "Cloud sync failed for appId=$appId: ${err.message}", err)
        return result(SyncStatus.ERROR, err.message ?: err.javaClass.simpleName)
    }

    private fun result(status: Int, message: String? = null): SyncResult = SyncResult().apply {
        this.status = status
        this.message = message
        this.syncedAtEpochMs = clock()
    }

    private fun mapDirection(raw: Int): CloudSyncDirection = when (raw) {
        SyncDirection.UPLOAD -> CloudSyncDirection.UPLOAD
        SyncDirection.MANUAL -> CloudSyncDirection.MANUAL
        else -> CloudSyncDirection.DOWNLOAD
    }

    private fun mapResolution(raw: Int): CloudSyncResolution = when (raw) {
        SyncResolution.KEEP_LOCAL -> CloudSyncResolution.KEEP_LOCAL
        SyncResolution.KEEP_REMOTE -> CloudSyncResolution.KEEP_REMOTE
        else -> CloudSyncResolution.AUTO
    }

    companion object {
        private const val TAG = "SteamCloudSync"
        private const val METERED_CAP_BYTES = 4L * 1024L * 1024L

        fun create(
            vault: CredentialVault,
            prefs: SteamRuntimePrefs,
            sessionManager: SteamSessionManager,
            catalog: SteamCatalogRepository,
            stateStore: SteamCloudStateStore,
        ): SteamCloudSyncManager = SteamCloudSyncManager(
            vault = vault,
            prefs = prefs,
            transport = JavaSteamCloudTransport(sessionManager),
            stateStore = stateStore,
            lookupGame = { appId, locale ->
                catalog.getCachedGame(appId, localeTag = locale)
                    ?: runCatching { catalog.getGame(appId, localeTag = locale) }.getOrNull()
            },
        )
    }
}
