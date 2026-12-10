package io.github.depotcore.amphora

import build.amphora.plugin.CatalogPage
import build.amphora.plugin.CompatTier
import build.amphora.plugin.ControllerSupport
import build.amphora.plugin.GameVariant
import build.amphora.plugin.InstallProgress
import build.amphora.plugin.InstallState
import build.amphora.plugin.LaunchTargetSpec
import build.amphora.plugin.PluginContract
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.SourceGame
import build.amphora.plugin.pluginError
import io.github.depotcore.core.DepotDownloadProgress
import io.github.depotcore.core.DepotDownloadStatus
import io.github.depotcore.core.SteamBranchSpec
import io.github.depotcore.core.SteamCompatTier
import io.github.depotcore.core.SteamControllerSupport
import io.github.depotcore.core.SteamErrorCode
import io.github.depotcore.core.SteamException
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.core.SteamLaunchTarget

/** Maps `:depotcore-core` domain models and exceptions onto Amphora Plugin Protocol v1.0 Parcelables. */
object SteamPluginMappers {
    private const val MAX_SUMMARY_CHARS = 240

    fun toPluginErrorCode(code: SteamErrorCode): Int = when (code) {
        SteamErrorCode.AUTH_REQUIRED -> PluginError.CODE_NEEDS_SETUP
        SteamErrorCode.ACCESS_DENIED, SteamErrorCode.UNSUPPORTED -> PluginError.CODE_UNSUPPORTED
        SteamErrorCode.NOT_FOUND -> PluginError.CODE_NOT_FOUND
        SteamErrorCode.NETWORK -> PluginError.CODE_NETWORK
        SteamErrorCode.STORAGE_FULL -> PluginError.CODE_STORAGE
        SteamErrorCode.CORRUPT -> PluginError.CODE_CORRUPT
        SteamErrorCode.IO -> PluginError.CODE_IO
        SteamErrorCode.UNKNOWN -> PluginError.CODE_UNKNOWN
    }

    fun toPluginError(e: SteamException, message: (Int) -> String): PluginError {
        val code = toPluginErrorCode(e.code)
        return pluginError(
            code = code,
            userMessage = message(code),
            debugMessage = e.message,
            retryable = e.retryable,
        )
    }

    fun toPluginException(e: SteamException, message: (Int) -> String): PluginException =
        PluginException(toPluginError(e, message))

    fun toInstallStatus(status: DepotDownloadStatus): Int = when (status) {
        DepotDownloadStatus.QUEUED -> InstallState.STATUS_QUEUED
        DepotDownloadStatus.RUNNING -> InstallState.STATUS_RUNNING
        DepotDownloadStatus.VERIFYING -> InstallState.STATUS_VERIFYING
        DepotDownloadStatus.PAUSED -> InstallState.STATUS_PAUSED
        DepotDownloadStatus.WAITING_SINK -> InstallState.STATUS_WAITING_HOST
        DepotDownloadStatus.DONE -> InstallState.STATUS_DONE
        DepotDownloadStatus.FAILED -> InstallState.STATUS_FAILED
        DepotDownloadStatus.CANCELLED -> InstallState.STATUS_CANCELLED
    }

    fun toInstallProgress(installId: String, p: DepotDownloadProgress): InstallProgress = InstallProgress().apply {
        this.installId = installId
        bytesDone = p.bytesDone
        bytesTotal = p.bytesTotal
        filesDone = p.filesDone
        filesTotal = p.filesTotal
        speedBps = p.speedBps
        etaSeconds = p.etaSeconds
    }

    fun toLaunchTargetSpec(t: SteamLaunchTarget): LaunchTargetSpec = LaunchTargetSpec().apply {
        exeRelPath = t.exeRelPath
        workingDirRel = t.workingDirRel
        args = t.args.toTypedArray()
        label = t.label
        primary = t.primary
    }

    fun computeUnsupportedReason(
        game: SteamGameRecord,
        noWindowsMsg: String,
        antiCheatMsg: (String) -> String,
    ): String? {
        if (game.unsupportedAntiCheat != null) {
            return antiCheatMsg(game.unsupportedAntiCheat!!)
        }
        if (!game.hasWindowsSupport) {
            return noWindowsMsg
        }
        if (game.canInstallForAccount && game.changeNumber > 0 && game.branches.isEmpty()) {
            return noWindowsMsg
        }
        return null
    }

    fun toSummary(game: SteamGameRecord, noWindowsMsg: String, antiCheatMsg: (String) -> String): SourceGame =
        SourceGame().apply {
            sourceGameId = game.appId.toString()
            title = game.title
            developer = game.developer ?: game.publisher
            steamAppId = game.appId.toLong()
            sizeBytes = game.defaultBranch?.sizeBytes ?: 0L
            version = game.defaultBranch?.buildId?.takeIf { it.isNotBlank() }?.let { "build $it" }
            unsupportedReason = computeUnsupportedReason(game, noWindowsMsg, antiCheatMsg)
            variants = emptyList()
            summary = game.summary?.take(MAX_SUMMARY_CHARS)
            storeUrl = game.storeUrl
            owned = game.canInstallForAccount
            priceLabel = if (game.owned) null else game.priceDisplay
            compatTier = toCompatTier(game.compatTier)
            compatNote = game.compatNote?.take(MAX_SUMMARY_CHARS)
            controllerSupport = toControllerSupport(game.controllerSupport)
            preferDirectTouch = game.preferDirectTouch
        }

    fun toCompatTier(tier: SteamCompatTier): Int = when (tier) {
        SteamCompatTier.UNKNOWN -> CompatTier.UNKNOWN
        SteamCompatTier.UNSUPPORTED -> CompatTier.UNSUPPORTED
        SteamCompatTier.PLAYABLE -> CompatTier.PLAYABLE
        SteamCompatTier.VERIFIED -> CompatTier.VERIFIED
    }

    fun toControllerSupport(support: SteamControllerSupport): Int = when (support) {
        SteamControllerSupport.UNKNOWN -> ControllerSupport.UNKNOWN
        SteamControllerSupport.NONE -> ControllerSupport.NONE
        SteamControllerSupport.PARTIAL -> ControllerSupport.PARTIAL
        SteamControllerSupport.FULL -> ControllerSupport.FULL
    }

    fun toDetail(
        game: SteamGameRecord,
        noWindowsMsg: String,
        antiCheatMsg: (String) -> String,
        defaultBranchLabel: (String) -> String,
        branchLabel: (String, String) -> String,
    ): SourceGame = toSummary(game, noWindowsMsg, antiCheatMsg).apply {
        variants = if (unsupportedReason != null || !owned) {
            emptyList()
        } else {
            game.branches.map { toGameVariant(it, defaultBranchLabel, branchLabel) }
        }
    }

    fun toGameVariant(
        branch: SteamBranchSpec,
        defaultLabel: (String) -> String,
        branchLabel: (String, String) -> String,
    ): GameVariant = GameVariant().apply {
        id = branch.name
        label = if (branch.name == "public") {
            defaultLabel(branch.buildId.ifBlank { "latest" })
        } else {
            branchLabel(
                branch.description?.takeIf {
                    it.isNotBlank()
                } ?: branch.name,
                branch.buildId.ifBlank { "latest" },
            )
        }
        sizeBytes = branch.sizeBytes
        buildToken = branch.buildToken
        isDefault = branch.isDefault
    }
}

/**
 * Slices a list of [SourceGame] into [CatalogPage] chunks that strictly obey both `pageSize`
 * and the 64 KB Binder parcel cap (`PluginContract.MAX_PAGE_BYTES`).
 */
object CatalogSlicer {
    private const val SAFE_PAGE_BYTES = 56 * 1024

    fun slice(items: List<SourceGame>, pageToken: String?, pageSize: Int): CatalogPage {
        val limit = pageSize.coerceIn(1, PluginContract.MAX_PAGE_SIZE)
        val start = pageToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (start >= items.size) {
            return CatalogPage().apply {
                games = emptyList()
                nextPageToken = null
            }
        }

        val page = ArrayList<SourceGame>(limit.coerceAtMost(items.size - start))
        var estimatedBytes = 128
        var idx = start
        while (idx < items.size && page.size < limit) {
            val item = items[idx]
            val itemBytes = estimateBytes(item)
            if (page.isNotEmpty() && estimatedBytes + itemBytes > SAFE_PAGE_BYTES) break
            page += item
            estimatedBytes += itemBytes
            idx++
        }

        return CatalogPage().apply {
            games = page
            nextPageToken = if (idx < items.size) idx.toString() else null
        }
    }

    fun estimateBytes(g: SourceGame): Int {
        var bytes = 112
        bytes += utf16Bytes(g.sourceGameId)
        bytes += utf16Bytes(g.title)
        bytes += utf16Bytes(g.developer)
        bytes += utf16Bytes(g.version)
        bytes += utf16Bytes(g.unsupportedReason)
        bytes += utf16Bytes(g.summary)
        bytes += utf16Bytes(g.storeUrl)
        bytes += utf16Bytes(g.priceLabel)
        bytes += utf16Bytes(g.compatNote)
        for (v in g.variants.orEmpty()) {
            bytes += 48 + utf16Bytes(v.id) + utf16Bytes(v.label) + utf16Bytes(v.buildToken)
        }
        return bytes
    }

    private fun utf16Bytes(s: String?): Int = if (s == null) 4 else 12 + s.length * 2
}
