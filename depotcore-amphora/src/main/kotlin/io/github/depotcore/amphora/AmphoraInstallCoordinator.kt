package io.github.depotcore.amphora

import build.amphora.plugin.FileBroker
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallCallback
import build.amphora.plugin.InstallProgress
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.pluginError
import io.github.depotcore.core.DepotDownloadHandle
import io.github.depotcore.core.DepotDownloadListener
import io.github.depotcore.core.DepotDownloadProgress
import io.github.depotcore.core.DepotDownloadResult
import io.github.depotcore.core.DepotDownloadStatus
import io.github.depotcore.core.DepotFileSink
import io.github.depotcore.core.SteamBinaryArch
import io.github.depotcore.core.SteamBranchSpec
import io.github.depotcore.core.SteamDepotDownloader
import io.github.depotcore.core.SteamException
import io.github.depotcore.core.SteamGameRecord
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Background transfer anchor (API 34+ UIDT Job in production, no-op in JVM tests). */
interface SteamTransferAnchor {
    fun start(installId: String, title: String, estimatedBytes: Long, allowMetered: Boolean)
    fun stop(installId: String)

    object None : SteamTransferAnchor {
        override fun start(installId: String, title: String, estimatedBytes: Long, allowMetered: Boolean) = Unit
        override fun stop(installId: String) = Unit
    }
}

/**
 * Thin Amphora Plugin Protocol v1.0 install coordinator delegating all Steam depot transfer work
 * to `:depotcore-core`'s [SteamDepotDownloader].
 *
 * Enforces per-`callerUid` isolation (`callerUid to installId`), persistent crash-recovery
 * (`attachInstall`), and `onHostDisconnected` -> `STATUS_WAITING_HOST` transitions.
 */
class AmphoraInstallCoordinator(
    private val downloader: SteamDepotDownloader,
    private val store: SteamInstallStore,
    private val gameLookup: (appId: Int, locale: String) -> SteamGameRecord?,
    private val message: (Int) -> String,
    private val sinkFactory: (FileBroker) -> DepotFileSink = ::AmphoraBrokerSink,
    private val anchor: SteamTransferAnchor = SteamTransferAnchor.None,
) {
    private class LiveTask(val bridge: CallbackBridge, @Volatile var handle: DepotDownloadHandle? = null)

    private val tasks = ConcurrentHashMap<Pair<Int, String>, LiveTask>()
    private val keyLocks = ConcurrentHashMap<Pair<Int, String>, Any>()

    private fun keyLock(key: Pair<Int, String>): Any = keyLocks.computeIfAbsent(key) { Any() }

    fun isRunning(installId: String): Boolean =
        tasks.entries.any { (key, task) -> key.second == installId && task.handle?.isTerminal() != true }

    /** Looks up the persisted binary architecture recorded for a completed install of `(callerUid, appId)`. */
    fun findInstalledBinaryArch(callerUid: Int, appId: Int, exeRelPath: String? = null): SteamBinaryArch? =
        store.findBinaryArch(callerUid, appId, exeRelPath)

    /** Looks up the persisted entitled/installed DLC IDs recorded for a completed install of `(callerUid, appId)`. */
    fun findInstalledOwnedDlcIds(callerUid: Int, appId: Int): Set<Int> = store.findOwnedDlcIds(callerUid, appId)

    fun start(
        callerUid: Int,
        game: SteamGameRecord,
        branch: SteamBranchSpec,
        req: InstallRequest,
        sink: FileBroker,
        cb: InstallCallback,
    ): String {
        val installId = "${game.appId}-${UUID.randomUUID().toString().substring(0, 8)}"
        val initial = StoredSteamInstall(
            callerUid = callerUid,
            installId = installId,
            appId = game.appId,
            sourceGameId = game.appId.toString(),
            variantId = branch.name,
            gameTitle = game.title,
            buildToken = branch.buildToken,
            installedToken = req.installedToken,
            verify = req.verify,
            locale = req.locale.orEmpty().ifBlank { "en-US" },
            allowMetered = req.allowMetered,
            expectedBytes = branch.sizeBytes,
            status = InstallState.STATUS_QUEUED,
            bytesTotal = branch.sizeBytes,
            ownedDlcIds = game.ownedDlcIds,
        )
        val key = callerUid to installId
        synchronized(keyLock(key)) {
            store.put(initial)
            launchLiveTaskLocked(key, initial, game, branch, sink, cb)
        }
        return installId
    }

    fun attach(callerUid: Int, installId: String, sink: FileBroker, cb: InstallCallback) {
        val key = callerUid to installId
        synchronized(keyLock(key)) {
            val live = tasks[key]
            val handle = live?.handle
            if (live != null && handle != null && !handle.isTerminal()) {
                live.bridge.reattach(cb, handle)
                handle.reattach(sinkFactory(sink), live.bridge)
                return
            }
            if (live != null && handle != null && handle.isTerminal()) {
                tasks.remove(key, live)
            }

            val persisted = store.get(callerUid, installId)
                ?: throw PluginException(pluginError(PluginError.CODE_NOT_FOUND, message(PluginError.CODE_NOT_FOUND)))

            if (persisted.isTerminal) {
                if (persisted.bytesDone > 0L || persisted.filesDone > 0) {
                    cb.onProgress(
                        InstallProgress().apply {
                            this.installId = persisted.installId
                            bytesDone = persisted.bytesDone
                            bytesTotal = persisted.bytesTotal
                            filesDone = persisted.filesDone
                            filesTotal = persisted.filesTotal
                            speedBps = 0L
                            etaSeconds = -1
                        },
                    )
                }
                cb.onState(persisted.toInstallState())
                return
            }

            val game = gameLookup(persisted.appId, persisted.locale)
            val branch = game?.branches?.firstOrNull { it.name == persisted.variantId }
                ?: game?.defaultBranch
            if (game == null || branch == null) {
                val failed = persisted.copy(
                    status = InstallState.STATUS_FAILED,
                    errorCode = PluginError.CODE_NOT_FOUND,
                    errorUserMessage = message(PluginError.CODE_NOT_FOUND),
                    errorRetryable = true,
                )
                store.put(failed)
                cb.onState(failed.toInstallState())
                return
            }

            launchLiveTaskLocked(key, persisted, game, branch, sink, cb)
        }
    }

    fun control(callerUid: Int, installId: String, action: Int) {
        val key = callerUid to installId
        synchronized(keyLock(key)) {
            val live = tasks[key]
            if (live != null) {
                when (action) {
                    InstallAction.PAUSE -> live.handle?.pause()
                    InstallAction.RESUME -> live.handle?.resume()
                    InstallAction.CANCEL -> live.handle?.cancel()
                    InstallAction.FORGET -> {
                        live.bridge.markForgotten()
                        live.handle?.cancel()
                        tasks.remove(key, live)
                        store.remove(callerUid, installId)
                        anchor.stop(installId)
                    }
                }
                return
            }

            val persisted = store.get(callerUid, installId)
                ?: throw PluginException(pluginError(PluginError.CODE_NOT_FOUND, message(PluginError.CODE_NOT_FOUND)))
            when (action) {
                InstallAction.FORGET -> {
                    store.remove(callerUid, installId)
                    anchor.stop(installId)
                }
                InstallAction.CANCEL -> {
                    if (!persisted.isTerminal) {
                        store.put(persisted.copy(status = InstallState.STATUS_CANCELLED))
                    }
                    store.clearChunkState(installId)
                    anchor.stop(installId)
                }
                InstallAction.PAUSE, InstallAction.RESUME -> Unit
            }
        }
    }

    fun onHostDisconnected(callerUid: Int, installId: String) {
        tasks[callerUid to installId]?.handle?.markSinkDisconnected()
    }

    private fun launchLiveTaskLocked(
        key: Pair<Int, String>,
        initial: StoredSteamInstall,
        game: SteamGameRecord,
        branch: SteamBranchSpec,
        sink: FileBroker,
        cb: InstallCallback,
    ) {
        val bridge = CallbackBridge(key, initial, cb)
        val live = LiveTask(bridge)
        bridge.owner = live
        // Register tasks[key] BEFORE starting anchor or downloader so UIDT isRunning() sees it
        // immediately and fast completions can cleanly remove tasks[key].
        tasks[key] = live
        val previousFilesByDepot = if (initial.installedToken != null || initial.verify) {
            store.loadInstalledFilesByDepot(initial.callerUid, initial.appId)
        } else {
            emptyMap()
        }
        val handle = try {
            downloader.start(
                taskId = initial.installId,
                game = game,
                branch = branch,
                sink = sinkFactory(sink),
                listener = bridge,
                installedToken = initial.installedToken,
                verify = initial.verify,
                initialBytesTotal = branch.sizeBytes,
                previousFilesByDepot = previousFilesByDepot,
            )
        } catch (t: Throwable) {
            tasks.remove(key, live)
            throw t
        }
        live.handle = handle
        anchor.start(initial.installId, game.title, branch.sizeBytes, initial.allowMetered)
    }

    private inner class CallbackBridge(
        private val key: Pair<Int, String>,
        initial: StoredSteamInstall,
        initialCb: InstallCallback,
    ) : DepotDownloadListener {
        private val lock = Any()
        private val forgotten = AtomicBoolean(false)
        private var record: StoredSteamInstall = initial
        private var callback: InstallCallback = initialCb

        @Volatile var owner: LiveTask? = null

        fun markForgotten() {
            synchronized(lock) {
                forgotten.set(true)
            }
        }

        fun reattach(newCb: InstallCallback, handle: DepotDownloadHandle) {
            val snap: StoredSteamInstall
            val prog = handle.currentProgress()
            synchronized(lock) {
                if (forgotten.get()) return
                callback = newCb
                snap = record
            }
            if (prog.bytesDone > 0L || prog.filesDone > 0) {
                newCb.onProgress(SteamPluginMappers.toInstallProgress(snap.installId, prog))
            }
            newCb.onState(snap.toInstallState())
        }

        override fun onStatus(status: DepotDownloadStatus) {
            val mapped = SteamPluginMappers.toInstallStatus(status)
            val snap: StoredSteamInstall
            val cb: InstallCallback
            synchronized(lock) {
                if (forgotten.get()) return
                record = record.copy(status = mapped)
                if (mapped == InstallState.STATUS_QUEUED ||
                    mapped == InstallState.STATUS_RUNNING ||
                    mapped == InstallState.STATUS_VERIFYING ||
                    mapped == InstallState.STATUS_PAUSED ||
                    mapped == InstallState.STATUS_WAITING_HOST
                ) {
                    store.put(record)
                }
                snap = record
                cb = callback
            }
            cb.onState(snap.toInstallState())
        }

        override fun onProgress(progress: DepotDownloadProgress) {
            val cb: InstallCallback
            val id: String
            synchronized(lock) {
                if (forgotten.get()) return
                record = record.copy(
                    bytesDone = progress.bytesDone,
                    bytesTotal = progress.bytesTotal,
                    filesDone = progress.filesDone,
                    filesTotal = progress.filesTotal,
                )
                id = record.installId
                cb = callback
            }
            cb.onProgress(SteamPluginMappers.toInstallProgress(id, progress))
        }

        override fun onComplete(result: DepotDownloadResult) {
            val snap: StoredSteamInstall
            val cb: InstallCallback
            synchronized(lock) {
                if (forgotten.get()) {
                    cleanupTask()
                    return
                }
                record = record.copy(
                    status = InstallState.STATUS_DONE,
                    bytesDone = record.bytesTotal,
                    filesDone = record.filesTotal,
                    resultTargets = result.launchTargets.map {
                        StoredLaunchTarget(
                            exeRelPath = it.exeRelPath,
                            workingDirRel = it.workingDirRel,
                            args = it.args,
                            label = it.label,
                            primary = it.primary,
                            binaryArch = it.binaryArch,
                        )
                    },
                    resultSizeBytes = result.sizeBytes,
                    ownedDlcIds = result.installedDlcIds,
                    errorCode = null,
                    errorUserMessage = null,
                    errorDebugMessage = null,
                )
                store.put(record)
                if (result.installedFilesByDepot.isNotEmpty()) {
                    store.saveInstalledFilesByDepot(record.callerUid, record.appId, result.installedFilesByDepot)
                }
                snap = record
                cb = callback
            }
            cleanupTask()
            anchor.stop(snap.installId)
            cb.onState(snap.toInstallState())
        }

        override fun onFailed(error: SteamException) {
            val err = SteamPluginMappers.toPluginError(error, message)
            val snap: StoredSteamInstall
            val cb: InstallCallback
            synchronized(lock) {
                if (forgotten.get()) {
                    cleanupTask()
                    return
                }
                record = record.copy(
                    status = InstallState.STATUS_FAILED,
                    errorCode = err.code,
                    errorUserMessage = err.userMessage,
                    errorDebugMessage = err.debugMessage,
                    errorRetryable = err.retryable,
                )
                store.put(record)
                snap = record
                cb = callback
            }
            cleanupTask()
            anchor.stop(snap.installId)
            cb.onState(snap.toInstallState())
        }

        override fun onCancelled() {
            val snap: StoredSteamInstall
            val cb: InstallCallback
            synchronized(lock) {
                if (forgotten.get()) {
                    cleanupTask()
                    return
                }
                record = record.copy(status = InstallState.STATUS_CANCELLED)
                store.put(record)
                snap = record
                cb = callback
            }
            cleanupTask()
            anchor.stop(snap.installId)
            cb.onState(snap.toInstallState())
        }

        private fun cleanupTask() {
            owner?.let { tasks.remove(key, it) }
        }
    }
}
