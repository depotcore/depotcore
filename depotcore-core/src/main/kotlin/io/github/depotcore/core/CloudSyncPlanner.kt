package io.github.depotcore.core

import java.util.Locale

/**
 * Pure three-way Steam Cloud sync planner (Base vs Local vs Remote, 19-CLOUD-SYNC-DESIGN §5.2).
 *
 * Whole-game conflict granularity (matching desktop Steam): when both local and remote diverged,
 * never silently auto-merge unrelated files that could tear multi-file saves.
 */
object CloudSyncPlanner {
    private const val MAX_CONFLICT_DIFFS = 16

    fun plan(
        base: CloudSyncState?,
        localFiles: List<CloudLocalFile>,
        remote: CloudRemoteChangelist,
        mapper: SteamCloudPathMapper,
        direction: CloudSyncDirection,
        resolution: CloudSyncResolution = CloudSyncResolution.AUTO,
    ): CloudSyncPlan {
        // 1. Filter remote to Windows-applicable active files mapped into our virtual broker roots.
        val activeRemoteByKey = LinkedHashMap<String, CloudDownloadOp>()
        var unmappedRemote = 0
        for (rf in remote.files) {
            if (!rf.isWindowsApplicable) continue
            if (rf.persistState != CloudStoragePersistState.PERSISTED) continue
            val brokerPath = mapper.cloudPathToBrokerPath(rf.cloudPath)
            if (brokerPath == null) {
                unmappedRemote++
                continue
            }
            val key = mapper.normalizeKey(rf.cloudPath)
            val existing = activeRemoteByKey[key]
            if (existing == null || rf.timestampSec >= existing.remote.timestampSec) {
                activeRemoteByKey[key] = CloudDownloadOp(remote = rf, brokerRelPath = brokerPath)
            }
        }

        // 2. Index local files by normalized canonical cloudPath.
        val localByKey = LinkedHashMap<String, CloudLocalFile>()
        for (lf in localFiles) {
            localByKey[mapper.normalizeKey(lf.cloudPath)] = lf
        }

        // 3. If app has no cloud files remotely, no local scan rules, and no base, it's unsupported.
        if (mapper.scanRules.isEmpty() && activeRemoteByKey.isEmpty() && base == null) {
            return CloudSyncPlan(status = CloudPlanStatus.SKIPPED_UNSUPPORTED, unmappedRemoteCount = unmappedRemote)
        }

        // 4. Explicit conflict resolution overrides take precedence immediately.
        if (resolution == CloudSyncResolution.KEEP_LOCAL) {
            return buildPushPlan(localByKey, activeRemoteByKey, unmappedRemote)
        }
        if (resolution == CloudSyncResolution.KEEP_REMOTE) {
            return buildPullPlan(localByKey, activeRemoteByKey, mapper, unmappedRemote)
        }

        // 5. Compute whether local and remote are already byte-for-byte identical.
        val sidesMatch = setsMatchBySha(localByKey, activeRemoteByKey)
        if (sidesMatch) {
            return CloudSyncPlan(
                status = CloudPlanStatus.UP_TO_DATE,
                unmappedRemoteCount = unmappedRemote,
                establishBaselineOnly =
                base == null || base.lastChangeNumber != remote.currentChangeNumber || base.pendingUpload,
            )
        }

        // 6. First sync (no baseline yet).
        if (base == null) {
            return when {
                activeRemoteByKey.isEmpty() && localByKey.isNotEmpty() -> {
                    if (direction == CloudSyncDirection.DOWNLOAD) {
                        // Nothing in cloud yet; do not overwrite local saves before launch.
                        CloudSyncPlan(status = CloudPlanStatus.UP_TO_DATE, unmappedRemoteCount = unmappedRemote)
                    } else {
                        buildPushPlan(localByKey, activeRemoteByKey, unmappedRemote)
                    }
                }
                activeRemoteByKey.isNotEmpty() && localByKey.isEmpty() -> {
                    if (direction == CloudSyncDirection.UPLOAD) {
                        // Never wipe cloud on upload when we never established a baseline!
                        buildConflictPlan(localByKey, activeRemoteByKey, unmappedRemote)
                    } else {
                        buildPullPlan(localByKey, activeRemoteByKey, mapper, unmappedRemote)
                    }
                }
                else -> {
                    // Both local and remote are non-empty and differ with no baseline -> ask user!
                    buildConflictPlan(localByKey, activeRemoteByKey, unmappedRemote)
                }
            }
        }

        // 7. Three-way comparison against persisted baseline.
        val baseEntries = base.entries.entries.associate { (k, v) ->
            mapper.normalizeKey(v.cloudPath.ifBlank { k }) to v
        }
        // Guard against catastrophic cloud wipe: when a persisted baseline tracked saves
        // but local now scans completely empty (fresh prefix, reinstall, renamed EXE, or
        // changed save root), never treat total local absence as an automatic remote delete.
        if (baseEntries.isNotEmpty() && localByKey.isEmpty() && activeRemoteByKey.isNotEmpty()) {
            return if (direction == CloudSyncDirection.DOWNLOAD && !base.pendingUpload) {
                buildPullPlan(localByKey, activeRemoteByKey, mapper, unmappedRemote)
            } else {
                buildConflictPlan(localByKey, activeRemoteByKey, unmappedRemote)
            }
        }
        val remoteChanged =
            remote.currentChangeNumber > base.lastChangeNumber ||
                !remoteMatchesBase(activeRemoteByKey, baseEntries)
        val localChanged =
            base.pendingUpload ||
                !localMatchesBase(localByKey, baseEntries)

        return when {
            !remoteChanged && !localChanged ->
                CloudSyncPlan(status = CloudPlanStatus.UP_TO_DATE, unmappedRemoteCount = unmappedRemote)

            remoteChanged && !localChanged -> {
                when (direction) {
                    CloudSyncDirection.DOWNLOAD, CloudSyncDirection.MANUAL ->
                        buildPullPlan(localByKey, activeRemoteByKey, mapper, unmappedRemote)
                    CloudSyncDirection.UPLOAD ->
                        // Another device uploaded while this session ran, even though local didn't change?
                        // Never overwrite newer remote; signal conflict/pull needed.
                        buildConflictPlan(localByKey, activeRemoteByKey, unmappedRemote)
                }
            }

            !remoteChanged && localChanged -> {
                when (direction) {
                    CloudSyncDirection.UPLOAD, CloudSyncDirection.MANUAL ->
                        buildPushPlan(localByKey, activeRemoteByKey, unmappedRemote)
                    CloudSyncDirection.DOWNLOAD -> {
                        if (base.pendingUpload) {
                            // Flush deferred offline upload before launching so saves stay synced.
                            buildPushPlan(localByKey, activeRemoteByKey, unmappedRemote)
                        } else {
                            // Local has newer unsynced edits and remote hasn't moved: keep local, launch cleanly.
                            CloudSyncPlan(status = CloudPlanStatus.UP_TO_DATE, unmappedRemoteCount = unmappedRemote)
                        }
                    }
                }
            }

            else -> {
                // Both sides changed relative to baseline -> whole-game conflict.
                buildConflictPlan(localByKey, activeRemoteByKey, unmappedRemote)
            }
        }
    }

    private fun buildPullPlan(
        localByKey: Map<String, CloudLocalFile>,
        remoteByKey: Map<String, CloudDownloadOp>,
        mapper: SteamCloudPathMapper,
        unmappedRemote: Int,
    ): CloudSyncPlan {
        val downloads = ArrayList<CloudDownloadOp>()
        for ((key, op) in remoteByKey) {
            val local = localByKey[key]
            if (local == null || !local.sha1Hex.equals(op.remote.sha1Hex, ignoreCase = true)) {
                downloads += op
            }
        }
        val remoteBrokerPathsLower =
            remoteByKey.values.mapTo(HashSet(remoteByKey.size)) {
                it.brokerRelPath.replace('\\', '/').trim('/').lowercase(Locale.ROOT)
            }
        val localDeletes = ArrayList<String>()
        for ((key, local) in localByKey) {
            val localBrokerLower = local.brokerRelPath.replace('\\', '/').trim('/').lowercase(Locale.ROOT)
            if (key !in remoteByKey &&
                localBrokerLower !in remoteBrokerPathsLower &&
                mapper.matchesAnyScanRule(local.brokerRelPath)
            ) {
                localDeletes += local.brokerRelPath
            }
        }
        return if (downloads.isEmpty() && localDeletes.isEmpty()) {
            CloudSyncPlan(status = CloudPlanStatus.UP_TO_DATE, unmappedRemoteCount = unmappedRemote)
        } else {
            CloudSyncPlan(
                status = CloudPlanStatus.EXECUTE,
                downloads = downloads,
                localDeletes = localDeletes,
                unmappedRemoteCount = unmappedRemote,
            )
        }
    }

    private fun buildPushPlan(
        localByKey: Map<String, CloudLocalFile>,
        remoteByKey: Map<String, CloudDownloadOp>,
        unmappedRemote: Int,
    ): CloudSyncPlan {
        val uploads = ArrayList<CloudLocalFile>()
        for ((key, local) in localByKey) {
            val remote = remoteByKey[key]?.remote
            if (remote == null || !remote.sha1Hex.equals(local.sha1Hex, ignoreCase = true)) {
                // Preserve Valve's existing remote cloudPath spelling (e.g. root alias or {64BitSteamID})
                // so updates replace the existing cloud object in place instead of creating duplicates.
                uploads +=
                    if (remote != null && remote.cloudPath != local.cloudPath) {
                        local.copy(cloudPath = remote.cloudPath)
                    } else {
                        local
                    }
            }
        }
        val remoteDeletes = ArrayList<String>()
        for ((key, op) in remoteByKey) {
            if (key !in localByKey) {
                remoteDeletes += op.remote.cloudPath
            }
        }
        return if (uploads.isEmpty() && remoteDeletes.isEmpty()) {
            CloudSyncPlan(status = CloudPlanStatus.UP_TO_DATE, unmappedRemoteCount = unmappedRemote)
        } else {
            CloudSyncPlan(
                status = CloudPlanStatus.EXECUTE,
                uploads = uploads,
                remoteDeletes = remoteDeletes,
                unmappedRemoteCount = unmappedRemote,
            )
        }
    }

    private fun buildConflictPlan(
        localByKey: Map<String, CloudLocalFile>,
        remoteByKey: Map<String, CloudDownloadOp>,
        unmappedRemote: Int,
    ): CloudSyncPlan {
        val localSummary = CloudSideStats(
            fileCount = localByKey.size,
            totalBytes = localByKey.values.sumOf { it.size },
            latestMtimeMs = localByKey.values.maxOfOrNull { it.mtimeMs } ?: 0L,
        )
        val latestRemote = remoteByKey.values.maxByOrNull { it.remote.timestampSec }
        val remoteSummary = CloudSideStats(
            fileCount = remoteByKey.size,
            totalBytes = remoteByKey.values.sumOf { it.remote.rawSize },
            latestMtimeMs = (latestRemote?.remote?.timestampSec ?: 0L) * 1000L,
            deviceName = latestRemote?.remote?.machineName?.takeIf { it.isNotBlank() },
        )
        val diffs = ArrayList<CloudConflictDiff>()
        val allKeys = LinkedHashSet<String>().apply {
            addAll(localByKey.keys)
            addAll(remoteByKey.keys)
        }
        for (key in allKeys) {
            if (diffs.size >= MAX_CONFLICT_DIFFS) break
            val local = localByKey[key]
            val remoteOp = remoteByKey[key]
            if (local != null && remoteOp != null &&
                local.sha1Hex.equals(remoteOp.remote.sha1Hex, ignoreCase = true)
            ) {
                continue
            }
            diffs += CloudConflictDiff(
                brokerRelPath = local?.brokerRelPath ?: remoteOp!!.brokerRelPath,
                cloudPath = local?.cloudPath ?: remoteOp!!.remote.cloudPath,
                localBytes = local?.size ?: 0L,
                localMtimeMs = local?.mtimeMs ?: 0L,
                remoteBytes = remoteOp?.remote?.rawSize ?: 0L,
                remoteMtimeMs = (remoteOp?.remote?.timestampSec ?: 0L) * 1000L,
            )
        }
        return CloudSyncPlan(
            status = CloudPlanStatus.CONFLICT,
            localSummary = localSummary,
            remoteSummary = remoteSummary,
            conflicts = diffs,
            unmappedRemoteCount = unmappedRemote,
        )
    }

    private fun setsMatchBySha(
        localByKey: Map<String, CloudLocalFile>,
        remoteByKey: Map<String, CloudDownloadOp>,
    ): Boolean {
        if (localByKey.size != remoteByKey.size) return false
        for ((key, local) in localByKey) {
            val remote = remoteByKey[key]?.remote ?: return false
            if (!local.sha1Hex.equals(remote.sha1Hex, ignoreCase = true)) return false
        }
        return true
    }

    private fun remoteMatchesBase(
        remoteByKey: Map<String, CloudDownloadOp>,
        base: Map<String, CloudTrackedEntry>,
    ): Boolean {
        if (remoteByKey.size != base.size) return false
        for ((key, op) in remoteByKey) {
            val entry = base[key] ?: return false
            if (!entry.sha1Hex.equals(op.remote.sha1Hex, ignoreCase = true)) return false
        }
        return true
    }

    private fun localMatchesBase(
        localByKey: Map<String, CloudLocalFile>,
        base: Map<String, CloudTrackedEntry>,
    ): Boolean {
        if (localByKey.size != base.size) return false
        for ((key, local) in localByKey) {
            val entry = base[key] ?: return false
            if (!entry.sha1Hex.equals(local.sha1Hex, ignoreCase = true)) return false
        }
        return true
    }
}
