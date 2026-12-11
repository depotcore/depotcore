package io.github.depotcore.core

/** Persistence state of a file in Steam Cloud (`ECloudStoragePersistState`). */
enum class CloudStoragePersistState {
    PERSISTED,
    FORGOTTEN,
    DELETED,
}

/** One file entry returned by Steam Cloud `GetAppFileChangelist`. */
data class CloudRemoteFile(
    /** Canonical Valve cloud path (e.g. `%WinMyDocuments%Studio/save.dat` or `slot0.sav`). */
    val cloudPath: String,
    /** Lowercase 40-char hex SHA-1 of the uncompressed file contents. */
    val sha1Hex: String,
    val rawSize: Long,
    /** Unix epoch seconds reported by Steam Cloud. */
    val timestampSec: Long,
    val persistState: CloudStoragePersistState,
    /** Bitmask of `ERemoteStoragePlatform` (0 or bit 0 set means Windows-applicable). */
    val platformsMask: Int = PLATFORM_ALL,
    /** Optional machine name that last uploaded this file. */
    val machineName: String? = null,
) {
    val isWindowsApplicable: Boolean
        get() = platformsMask == 0 || platformsMask == PLATFORM_ALL || (platformsMask and PLATFORM_WINDOWS) != 0

    companion object {
        const val PLATFORM_WINDOWS: Int = 1 shl 0
        const val PLATFORM_ALL: Int = -1
    }
}

/** Snapshot returned by `Cloud.GetAppFileChangelist`. */
data class CloudRemoteChangelist(val appId: Int, val currentChangeNumber: Long, val files: List<CloudRemoteFile>)

/** One scanned local save file mapped to its canonical Steam Cloud path. */
data class CloudLocalFile(
    val cloudPath: String,
    val brokerRelPath: String,
    val sha1Hex: String,
    val size: Long,
    val mtimeMs: Long,
)

/** Persisted baseline fingerprint for one synced file in `cloud-state/<appId>.json`. */
data class CloudTrackedEntry(
    val cloudPath: String,
    val brokerRelPath: String,
    val sha1Hex: String,
    val size: Long,
    val mtimeMs: Long,
    val remoteTimestampSec: Long,
)

/** Persisted per-app, per-account Steam Cloud baseline state. */
data class CloudSyncState(
    val appId: Int,
    val steamId64: Long,
    val lastChangeNumber: Long = 0L,
    val pendingUpload: Boolean = false,
    val entries: Map<String, CloudTrackedEntry> = emptyMap(),
)

enum class CloudSyncDirection {
    DOWNLOAD,
    UPLOAD,
    MANUAL,
}

enum class CloudSyncResolution {
    AUTO,
    KEEP_LOCAL,
    KEEP_REMOTE,
}

enum class CloudPlanStatus {
    UP_TO_DATE,
    EXECUTE,
    CONFLICT,
    SKIPPED_UNSUPPORTED,
}

data class CloudSideStats(
    val fileCount: Int,
    val totalBytes: Long,
    val latestMtimeMs: Long,
    val deviceName: String? = null,
)

data class CloudConflictDiff(
    val brokerRelPath: String,
    val cloudPath: String,
    val localBytes: Long,
    val localMtimeMs: Long,
    val remoteBytes: Long,
    val remoteMtimeMs: Long,
)

/** One remote file to download into [brokerRelPath]. */
data class CloudDownloadOp(val remote: CloudRemoteFile, val brokerRelPath: String)

/** Pure deterministic plan computed by [CloudSyncPlanner]. */
data class CloudSyncPlan(
    val status: CloudPlanStatus,
    val downloads: List<CloudDownloadOp> = emptyList(),
    val localDeletes: List<String> = emptyList(),
    val uploads: List<CloudLocalFile> = emptyList(),
    val remoteDeletes: List<String> = emptyList(),
    val localSummary: CloudSideStats? = null,
    val remoteSummary: CloudSideStats? = null,
    val conflicts: List<CloudConflictDiff> = emptyList(),
    val unmappedRemoteCount: Int = 0,
    /** True when local and remote already matched with no baseline yet (just persist baseline). */
    val establishBaselineOnly: Boolean = false,
) {
    val hasMutations: Boolean
        get() = downloads.isNotEmpty() || localDeletes.isNotEmpty() || uploads.isNotEmpty() ||
            remoteDeletes.isNotEmpty()
}
