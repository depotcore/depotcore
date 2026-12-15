package io.github.depotcore.core

/** Parsed depot assignment for a specific branch of a Steam app. */
data class SteamDepotSpec(
    val depotId: Int,
    val sourceAppId: Int,
    val manifestGid: Long,
    val sizeBytes: Long,
    val downloadBytes: Long,
    val osArch: String? = null,
    val language: String? = null,
    val dlcAppId: Int? = null,
)

/** Parsed installable branch (e.g. `public`, `beta`) with its Windows depots and deterministic token. */
data class SteamBranchSpec(
    val name: String,
    val buildId: String,
    val description: String? = null,
    val timeUpdated: Long = 0L,
    val isDefault: Boolean = false,
    val depots: List<SteamDepotSpec>,
) {
    val sizeBytes: Long get() = depots.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    val buildToken: String
        get() {
            val depotPart = depots
                .sortedBy { it.depotId }
                .joinToString(",") { "${it.depotId}:${java.lang.Long.toUnsignedString(it.manifestGid)}" }
            return "b:$buildId;$depotPart"
        }
}

/** Parsed Windows launch entry from AppInfo `config.launch`. */
data class SteamLaunchEntry(
    val exeRelPath: String,
    val workingDirRel: String?,
    val args: List<String>,
    val description: String?,
    val type: String?,
    val osArch: String?,
    val launchOptionKey: Int = 0,
)

/** Windows executable bitness inferred from AppInfo launch metadata, manifests, or depots. */
enum class SteamBinaryArch(val wireName: String) {
    X86("x86"),
    X64("x64"),
    ;

    companion object {
        fun fromWireName(raw: String?): SteamBinaryArch? = when (raw?.trim()?.lowercase()) {
            "x86", "32", "win32", "i386" -> X86
            "x64", "64", "win64", "amd64", "x86_64" -> X64
            else -> null
        }
    }
}

/** Validated launch target matching an actual installed `.exe` inside the game tree. */
data class SteamLaunchTarget(
    val exeRelPath: String,
    val workingDirRel: String?,
    val args: List<String>,
    val label: String,
    val primary: Boolean,
    val binaryArch: SteamBinaryArch? = null,
)

/** Candidate Steam CDN artwork URLs ordered from highest quality/localized to legacy fallbacks. */
data class SteamArtworkUrls(
    val coverCandidates: List<String>,
    val heroCandidates: List<String>,
    val iconCandidates: List<String>,
    val logoCandidates: List<String> = emptyList(),
)

/** Public Steam store search/featured item summary before PICS hydration. */
data class StoreItemHit(
    val appId: Int,
    val title: String,
    val priceDisplay: String?,
    val isFree: Boolean,
    val coverUrl: String?,
    val windowsSupported: Boolean,
)

/** One Steam Cloud (`ufs.savefiles`) save location rule from AppInfo. */
data class SteamSaveFileRule(
    val root: String,
    val path: String,
    val pattern: String? = null,
    val recursive: Boolean = false,
    /** Companion file extensions from `ufs.savefiles.<n>.siblings` (lowercased, without leading dot). */
    val siblings: List<String> = emptyList(),
)

/** Steam Cloud `ufs.rootoverrides` entry remapping a root for a specific OS. */
data class SteamCloudRootOverride(
    val root: String,
    val os: String,
    val useInstead: String,
    val addPath: String? = null,
    val pathReplacements: List<Pair<String, String>> = emptyList(),
)

/** Steam Cloud per-app storage limits parsed from AppInfo `ufs`. */
data class SteamCloudQuota(val maxBytes: Long = 0L, val maxNumFiles: Int = 0)

/** ARM64 / Steam Frame compatibility tier parsed from `common.steam_frame_compatibility.category`. */
enum class SteamCompatTier {
    UNKNOWN,
    UNSUPPORTED,
    PLAYABLE,
    VERIFIED,
}

/** Native gamepad support level parsed from `common.controller_support`. */
enum class SteamControllerSupport {
    UNKNOWN,
    NONE,
    PARTIAL,
    FULL,
}

/** Unified Steam game representation used across library, search, feeds, and downloader. */
data class SteamGameRecord(
    val appId: Int,
    val title: String,
    val developer: String?,
    val publisher: String?,
    val summary: String?,
    val changeNumber: Int,
    val owned: Boolean,
    val isFreeToPlay: Boolean,
    val priceDisplay: String?,
    val hasWindowsSupport: Boolean,
    val unsupportedAntiCheat: String?,
    val branches: List<SteamBranchSpec>,
    val launchEntries: List<SteamLaunchEntry>,
    val artwork: SteamArtworkUrls,
    val depotFromApps: Set<Int> = emptySet(),
    val lastPlayedEpochSec: Long = 0L,
    val playtimeMinutes: Int = 0,
    val ownedDlcIds: Set<Int> = emptySet(),
    /** Shared Steamworks Common Redistributables (`228980` / `sharedinstall`) depot IDs referenced by this app. */
    val sharedRedistDepotIds: Set<Int> = emptySet(),
    /** Windows save file locations declared in Steam AppInfo `ufs.savefiles`. */
    val cloudSavePaths: List<SteamSaveFileRule> = emptyList(),
    /** Steam Cloud storage quota limits declared in AppInfo `ufs`. */
    val cloudQuota: SteamCloudQuota = SteamCloudQuota(),
    /** Steam Cloud OS root overrides declared in AppInfo `ufs.rootoverrides`. */
    val cloudRootOverrides: List<SteamCloudRootOverride> = emptyList(),
    /** Valve ARM64 / Steam Frame compatibility tier (`common.steam_frame_compatibility.category`). */
    val compatTier: SteamCompatTier = SteamCompatTier.UNKNOWN,
    /** Concise human-readable caveat or unsupported reason from `steam_frame_compatibility.tests`. */
    val compatNote: String? = null,
    /** Controller support level declared in `common.controller_support`. */
    val controllerSupport: SteamControllerSupport = SteamControllerSupport.UNKNOWN,
    /** True when the game expects direct/absolute pointer input (`extended.absolutemousecoordinates` or mouse-only). */
    val preferDirectTouch: Boolean = false,
) {
    val storeUrl: String get() = "https://store.steampowered.com/app/$appId"

    val defaultBranch: SteamBranchSpec?
        get() = branches.firstOrNull { it.isDefault } ?: branches.firstOrNull()

    /** True if the user already owns this app or can claim it for free directly. */
    val canInstallForAccount: Boolean
        get() = owned || (isFreeToPlay && hasWindowsSupport)
}

/** High-level lifecycle state of a depot download/verify job. */
enum class DepotDownloadStatus {
    QUEUED,
    RUNNING,
    VERIFYING,
    PAUSED,
    WAITING_SINK,
    DONE,
    FAILED,
    CANCELLED,
}

/** Real-time progress snapshot emitted during a depot download. */
data class DepotDownloadProgress(
    val bytesDone: Long,
    val bytesTotal: Long,
    val filesDone: Int,
    val filesTotal: Int,
    val speedBps: Long,
    val etaSeconds: Int,
)

/** Final output of a completed depot download or verification. */
data class DepotDownloadResult(
    val appId: Int,
    val branchName: String,
    val buildToken: String,
    val sizeBytes: Long,
    val launchTargets: List<SteamLaunchTarget>,
    val binaryArch: SteamBinaryArch? = launchTargets.firstOrNull { it.primary }?.binaryArch
        ?: launchTargets.firstNotNullOfOrNull { it.binaryArch },
    val installedDlcIds: Set<Int> = emptySet(),
    val installedFilesByDepot: Map<Int, Set<String>> = emptyMap(),
)
