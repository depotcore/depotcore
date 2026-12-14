package io.github.depotcore.core

import android.util.Log
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Listener for lifecycle, progress, and terminal events of a [DepotDownloadHandle]. */
interface DepotDownloadListener {
    fun onStatus(status: DepotDownloadStatus) {}
    fun onProgress(progress: DepotDownloadProgress) {}
    fun onComplete(result: DepotDownloadResult) {}
    fun onFailed(error: SteamException) {}
    fun onCancelled() {}
}

/** Control handle for an active [SteamDepotDownloader] transfer. */
interface DepotDownloadHandle {
    val taskId: String
    fun isTerminal(): Boolean
    fun pause()
    fun resume()
    fun cancel()
    fun markSinkDisconnected()
    fun reattach(newSink: DepotFileSink, newListener: DepotDownloadListener)
    fun currentProgress(): DepotDownloadProgress
    fun currentStatus(): DepotDownloadStatus
}

/**
 * Storage-agnostic, convergent Steam Depot Downloader engine.
 *
 * Key guarantees:
 * - Works over any [DepotFileSink] (`LocalDirectoryFileSink`, SAF, or out-of-process `FileBroker`).
 * - Case-insensitive multi-depot path deduplication & directory casing canonicalization so Windows
 *   depots with mixed casing never split into duplicate sibling paths on Android ext4/f2fs.
 * - Explicit empty directory creation for manifest `Directory` entries.
 * - Graceful skip of unreachable depots (`ACCESS_DENIED`), including optional DLC depots and
 *   non-package leftovers such as press/QA builds, when at least one accessible depot remains.
 * - Single open [DepotWriteSession] per staged `.part` file + 8-way parallel small-file pipeline +
 *   async full-file SHA-1 verification/rename to eliminate tail-latency stalls between large files.
 * - Periodic mid-file chunk checkpoints (`ChunkCheckpointStore`) + manifest-level delta updates.
 * - Rolling 4-second throughput calculation excluding skipped/verified bytes.
 */
class SteamDepotDownloader(
    private val taskExecutor: ExecutorService,
    private val chunkExecutor: ExecutorService,
    private val depotSource: SteamDepotSource,
    private val checkpointStore: ChunkCheckpointStore,
    private val verifyExecutor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "steam-verify").apply { isDaemon = true }
    },
    private val maxConcurrentChunks: Int = 14,
    private val maxWritePermits: Int = Runtime.getRuntime().availableProcessors().coerceIn(4, 8),
) {
    private val writeSemaphore = Semaphore(maxWritePermits.coerceAtLeast(1))

    fun start(
        taskId: String,
        game: SteamGameRecord,
        branch: SteamBranchSpec,
        sink: DepotFileSink,
        listener: DepotDownloadListener,
        installedToken: String? = null,
        verify: Boolean = false,
        initialBytesTotal: Long = branch.sizeBytes,
        previousFilesByDepot: Map<Int, Set<String>> = emptyMap(),
    ): DepotDownloadHandle {
        val job = DownloadJob(
            taskId = taskId,
            game = game,
            branch = branch,
            sink = sink,
            listener = listener,
            installedToken = installedToken,
            verify = verify,
            initialBytesTotal = initialBytesTotal,
            previousFilesByDepot = previousFilesByDepot,
        )
        taskExecutor.execute { job.run() }
        return job
    }

    private inner class DownloadJob(
        override val taskId: String,
        private val game: SteamGameRecord,
        private val branch: SteamBranchSpec,
        @Volatile private var sink: DepotFileSink,
        @Volatile private var listener: DepotDownloadListener,
        private val installedToken: String?,
        private val verify: Boolean,
        initialBytesTotal: Long,
        private val previousFilesByDepot: Map<Int, Set<String>>,
    ) : DepotDownloadHandle {
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()

        @Volatile private var status = DepotDownloadStatus.QUEUED

        // Single authoritative base phase (QUEUED / RUNNING / VERIFYING); pause/sink-wait overlay it
        // so concurrent checkpoint() threads can never save PAUSED/WAITING_SINK as a resume target.
        @Volatile private var baseStatus = DepotDownloadStatus.QUEUED

        @Volatile private var paused = false

        @Volatile private var cancelled = false

        @Volatile private var sinkGone = false

        @Volatile private var terminal = false

        private val downloadEnded = AtomicBoolean(false)

        private val bytesDoneCounter = AtomicLong(0L)
        private val downloadedBytesCounter = AtomicLong(0L)
        private val filesDoneCounter = AtomicInteger(0)
        private val lastProgressEmitMs = AtomicLong(0L)
        private val speedLock = Any()
        private val speedSamples = ArrayDeque<Pair<Long, Long>>()

        @Volatile private var bytesTotal = initialBytesTotal

        @Volatile private var filesTotal = 0

        override fun isTerminal(): Boolean = terminal

        override fun currentStatus(): DepotDownloadStatus = status

        override fun currentProgress(): DepotDownloadProgress {
            val doneB = bytesDoneCounter.get()
            val totalB = bytesTotal
            val doneF = filesDoneCounter.get()
            val totalF = filesTotal
            return DepotDownloadProgress(
                bytesDone = if (totalB > 0L) doneB.coerceAtMost(totalB) else doneB,
                bytesTotal = totalB,
                filesDone = if (totalF > 0) doneF.coerceAtMost(totalF) else doneF,
                filesTotal = totalF,
                speedBps = 0L,
                etaSeconds = -1,
            )
        }

        override fun pause() {
            val transition = lock.withLock {
                if (!terminal && !cancelled) {
                    paused = true
                    changed.signalAll()
                    computeStatusTransitionLocked()
                } else {
                    null
                }
            }
            notifyTransition(transition)
        }

        override fun resume() {
            val transition = lock.withLock {
                if (!terminal && !cancelled) {
                    paused = false
                    changed.signalAll()
                    computeStatusTransitionLocked()
                } else {
                    null
                }
            }
            notifyTransition(transition)
        }

        override fun cancel() = lock.withLock {
            cancelled = true
            paused = false
            sinkGone = false
            changed.signalAll()
        }

        override fun markSinkDisconnected() {
            val transition = lock.withLock {
                if (!terminal && !cancelled) {
                    sinkGone = true
                    changed.signalAll()
                    computeStatusTransitionLocked()
                } else {
                    null
                }
            }
            notifyTransition(transition)
        }

        override fun reattach(newSink: DepotFileSink, newListener: DepotDownloadListener) {
            val transition = lock.withLock {
                sink = newSink
                listener = newListener
                sinkGone = false
                changed.signalAll()
                computeStatusTransitionLocked()
            }
            notifyTransition(transition)
        }

        fun run() {
            depotSource.beginDownload()
            try {
                setBaseStatus(DepotDownloadStatus.QUEUED)
                checkpoint()

                // Fast convergent path: same buildToken and not verifying, and primary exe already exists.
                if (!verify && installedToken == branch.buildToken) {
                    val (existingFiles, existingDirs) = retrySink { sink.listTree(EXCLUDE_PREFIXES) }
                    val targets = SteamLaunchResolver.resolveLaunchTargets(
                        launchEntries = game.launchEntries,
                        gameTitle = game.title,
                        installedFiles = existingFiles.keys,
                        installedDirs = existingDirs,
                        depots = branch.depots,
                        peArchReader = ::readInstalledPeArch,
                    )
                    if (targets.isNotEmpty()) {
                        completeSuccessfully(
                            targets,
                            existingFiles.values.sum(),
                            game.ownedDlcIds,
                            previousFilesByDepot,
                        )
                        return
                    }
                }

                val initialStatus = if (verify) DepotDownloadStatus.VERIFYING else DepotDownloadStatus.RUNNING
                setBaseStatus(initialStatus)

                val installedManifests = SteamLaunchResolver.parseInstalledManifests(installedToken)
                val depotsToProcess = branch.depots.filter { depot ->
                    verify || installedManifests[depot.depotId] != depot.manifestGid
                }.ifEmpty { branch.depots }

                // Resolve all required depot manifests first so total bytes/files are exact.
                // Gracefully skip unreachable depots (ACCESS_DENIED) when at least one accessible
                // depot remains. Besides optional DLC depots, AppInfo can list non-package depots
                // (e.g. "For Press" builds) whose public/manifest key is unavailable to everyone.
                val plans = ArrayList<DepotDownloadPlan>(depotsToProcess.size)
                val skippedDlcIds = LinkedHashSet<Int>()
                var firstDeniedErr: SteamException? = null
                for (depot in depotsToProcess) {
                    checkpoint()
                    try {
                        plans += depotSource.resolveDepotPlan(depot, branch.name)
                    } catch (e: SteamException) {
                        if (e.code == SteamErrorCode.ACCESS_DENIED) {
                            depot.dlcAppId?.let { skippedDlcIds += it }
                            Log.w(
                                TAG,
                                "Skipping inaccessible depot ${depot.depotId} (dlcApp=${depot.dlcAppId}): ${e.message}",
                            )
                            if (firstDeniedErr == null) firstDeniedErr = e
                        } else {
                            throw e
                        }
                    }
                }
                if (plans.isEmpty()) {
                    throw firstDeniedErr
                        ?: SteamException(SteamErrorCode.UNSUPPORTED, "No accessible depots in branch ${branch.name}")
                }

                // Merge files & directories across depots with case-insensitive Windows semantics.
                val merged = mergePlansCaseInsensitive(plans)
                val regularFiles = merged.regularFiles
                val explicitDirs = merged.directories

                val totalPlannedBytes = regularFiles.sumOf { it.second.totalSize.coerceAtLeast(0L) }
                bytesTotal = totalPlannedBytes
                filesTotal = regularFiles.size

                // Snapshot pre-existing files once so fresh installs skip thousands of per-file stat() IPCs,
                // while delta updates and crash-resumed installs still verify every file already on disk.
                val existingSnapshot = retrySink { sink.listTree(EXCLUDE_PREFIXES) }.first
                val existingFilesLower = existingSnapshot.keys.mapTo(HashSet(existingSnapshot.size)) {
                    it.lowercase(Locale.ROOT)
                }

                // Pre-check available storage before starting transfers.
                val allocatable = retrySink { sink.allocatableBytes() }
                if (allocatable > 0L && totalPlannedBytes > allocatable) {
                    val existingSum = if (installedToken != null || verify) {
                        existingSnapshot.values.sum()
                    } else {
                        0L
                    }
                    if (totalPlannedBytes - existingSum > allocatable) {
                        throw SteamException(
                            SteamErrorCode.STORAGE_FULL,
                            "Need $totalPlannedBytes bytes, allocatable $allocatable",
                            retryable = false,
                        )
                    }
                }

                val completedChunksMap = checkpointStore.loadCompletedChunks(taskId)
                bytesDoneCounter.set(0L)
                downloadedBytesCounter.set(0L)
                filesDoneCounter.set(0)
                resetSpeedWindow()

                val materializedLock = Any()
                val materializedFiles = LinkedHashMap<String, Long>()
                val materializedDirs = LinkedHashSet<String>()

                // Materialize explicit empty directories declared in the manifests.
                for (dir in explicitDirs) {
                    checkpoint()
                    runCatching { retrySink { sink.mkdirs(dir) } }
                    synchronized(materializedLock) {
                        materializedDirs += dir
                        collectParentDirs(dir, materializedDirs)
                    }
                }

                fun recordMaterialized(filePlan: DepotFilePlan) {
                    synchronized(materializedLock) {
                        materializedFiles[filePlan.relPath] = filePlan.totalSize
                        collectParentDirs(filePlan.relPath, materializedDirs)
                    }
                    filesDoneCounter.incrementAndGet()
                    emitProgress(force = false)
                }

                if (maxConcurrentChunks <= 1) {
                    for ((plan, filePlan) in regularFiles) {
                        checkpoint()
                        processFile(
                            plan = plan,
                            filePlan = filePlan,
                            completedChunksMap = completedChunksMap,
                            existingFilesLower = existingFilesLower,
                            verifyQueue = null,
                            onMaterialized = ::recordMaterialized,
                        )
                    }
                } else {
                    // Schedule multi-chunk large files FIRST (largest -> smallest) so concurrent
                    // 1 MiB chunk transfers saturate bandwidth immediately instead of stalling on
                    // hundreds of tiny metadata/config files up front.
                    val (smallFilesRaw, multiChunkRaw) = regularFiles.partition { it.second.chunks.size <= 1 }
                    val multiChunkFiles = multiChunkRaw.sortedByDescending { it.second.totalSize }
                    val smallFiles = smallFilesRaw.sortedByDescending { it.second.totalSize }

                    val pendingVerifies = ArrayDeque<Future<Unit>>()
                    try {
                        for ((plan, filePlan) in multiChunkFiles) {
                            checkpoint()
                            while (pendingVerifies.size >= MAX_PENDING_VERIFIES) {
                                awaitOne(pendingVerifies.removeFirst())
                            }
                            processFile(
                                plan = plan,
                                filePlan = filePlan,
                                completedChunksMap = completedChunksMap,
                                existingFilesLower = existingFilesLower,
                                verifyQueue = pendingVerifies,
                                onMaterialized = ::recordMaterialized,
                            )
                        }

                        if (smallFiles.isNotEmpty()) {
                            val smallConcurrency = minOf(maxConcurrentChunks, MAX_CONCURRENT_SMALL_FILES)
                            val inFlight = ArrayDeque<Future<Unit>>()
                            try {
                                for ((plan, filePlan) in smallFiles) {
                                    checkpoint()
                                    while (inFlight.size >= smallConcurrency) {
                                        awaitOne(inFlight.removeFirst())
                                    }
                                    inFlight.addLast(
                                        chunkExecutor.submit<Unit> {
                                            checkpoint()
                                            processFile(
                                                plan = plan,
                                                filePlan = filePlan,
                                                completedChunksMap = completedChunksMap,
                                                existingFilesLower = existingFilesLower,
                                                verifyQueue = null,
                                                onMaterialized = ::recordMaterialized,
                                            )
                                        },
                                    )
                                }
                                while (inFlight.isNotEmpty()) {
                                    awaitOne(inFlight.removeFirst())
                                }
                            } catch (e: Throwable) {
                                cancelAndDrain(inFlight)
                                throw e
                            }
                        }

                        while (pendingVerifies.isNotEmpty()) {
                            awaitOne(pendingVerifies.removeFirst())
                        }
                    } catch (e: Throwable) {
                        cancelAndDrain(pendingVerifies)
                        throw e
                    }
                }

                runCatching { retrySink { sink.delete(STAGING_ROOT, recursive = true) } }
                checkpointStore.clearChunkState(taskId)

                val nextFilesByDepot = buildNextFilesByDepot(
                    branch = branch,
                    processedPlans = plans,
                    mergedFiles = regularFiles,
                    previousFilesByDepot = previousFilesByDepot,
                )
                if (previousFilesByDepot.isNotEmpty()) {
                    pruneObsoleteManifestFiles(previousFilesByDepot, nextFilesByDepot)
                }

                val (allFilesMap, allDirsSet) = if (plans.size < branch.depots.size ||
                    previousFilesByDepot.isNotEmpty()
                ) {
                    retrySink { sink.listTree(EXCLUDE_PREFIXES) }
                } else {
                    materializedFiles to materializedDirs
                }

                val targets = SteamLaunchResolver.resolveLaunchTargets(
                    launchEntries = game.launchEntries,
                    gameTitle = game.title,
                    installedFiles = allFilesMap.keys,
                    installedDirs = allDirsSet,
                    depots = branch.depots,
                    peArchReader = ::readInstalledPeArch,
                )
                if (targets.isEmpty()) {
                    throw SteamException(
                        SteamErrorCode.UNSUPPORTED,
                        "No launchable Windows .exe found in installed depot files",
                        retryable = false,
                    )
                }

                val finalSize = allFilesMap.values.sum().coerceAtLeast(bytesTotal)
                val installedDlcIds = game.ownedDlcIds.filterTo(LinkedHashSet()) { it !in skippedDlcIds }
                completeSuccessfully(targets, finalSize, installedDlcIds, nextFilesByDepot)
            } catch (_: CancellationException) {
                finishCancelled()
            } catch (_: SecurityException) {
                finishCancelled()
            } catch (e: SteamException) {
                Log.e(TAG, "Download $taskId failed (${e.code}): ${e.message}", e)
                finishFailed(e)
            } catch (e: IOException) {
                Log.e(TAG, "Download $taskId failed (IOException): ${e.message}", e)
                finishFailed(SteamException(SteamErrorCode.NETWORK, e.message ?: "Network error", retryable = true, e))
            } catch (e: Throwable) {
                Log.e(TAG, "Download $taskId failed (${e.javaClass.simpleName}): ${e.message}", e)
                finishFailed(
                    SteamException(
                        SteamErrorCode.UNKNOWN,
                        "${e.javaClass.simpleName}: ${e.message}",
                        retryable = true,
                        e,
                    ),
                )
            } finally {
                endDownloadOnce()
            }
        }

        private fun readInstalledPeArch(relPath: String): SteamBinaryArch? = runCatching {
            retrySink { sink.openReadSession(relPath) }?.use { reader ->
                SteamLaunchResolver.detectPeBinaryArch(reader::readAt)
            }
        }.getOrNull()

        private fun endDownloadOnce() {
            if (downloadEnded.compareAndSet(false, true)) {
                depotSource.endDownload()
            }
        }

        private fun processFile(
            plan: DepotDownloadPlan,
            filePlan: DepotFilePlan,
            completedChunksMap: MutableMap<String, MutableSet<String>>,
            existingFilesLower: Set<String>,
            verifyQueue: ArrayDeque<Future<Unit>>?,
            onMaterialized: (DepotFilePlan) -> Unit,
        ) {
            val mayExistOnDisk = filePlan.relPath.lowercase(Locale.ROOT) in existingFilesLower
            if (filePlan.totalSize == 0L || filePlan.chunks.isEmpty()) {
                val existing = if (mayExistOnDisk) retrySink { sink.stat(filePlan.relPath) } else null
                if (existing == null || existing.isDir || existing.sizeBytes != 0L) {
                    retrySink { sink.createEmptyFile(filePlan.relPath) }
                }
                onMaterialized(filePlan)
                return
            }

            // Skip files already present with matching size and SHA-1 (convergent / verify / delta).
            val existingStat = if (mayExistOnDisk) retrySink { sink.stat(filePlan.relPath) } else null
            if (existingStat != null && !existingStat.isDir && existingStat.sizeBytes == filePlan.totalSize) {
                val existingSha = retrySink { sink.computeSha1(filePlan.relPath) }
                if (existingSha != null && existingSha.contentEquals(filePlan.sha1Hash)) {
                    bytesDoneCounter.addAndGet(filePlan.totalSize)
                    onMaterialized(filePlan)
                    return
                }
            }

            val partPath = "$STAGING_ROOT/${filePlan.relPath}.part"

            // Fast path for single-chunk files: verify SHA-1 in memory, write truncated .part in one step.
            if (filePlan.chunks.size == 1) {
                val chunk = filePlan.chunks[0]
                checkpoint()
                val decoded = depotSource.downloadChunk(plan, chunk) {
                    cancelled || Thread.currentThread().isInterrupted
                }
                checkpoint()
                val inMemoryShaMatches = chunk.offset == 0L &&
                    decoded.size.toLong() == filePlan.totalSize &&
                    (filePlan.sha1Hash.isEmpty() || SteamChunkCodec.sha1(decoded).contentEquals(filePlan.sha1Hash))
                if (!inMemoryShaMatches && filePlan.sha1Hash.isNotEmpty()) {
                    throw SteamException(
                        SteamErrorCode.CORRUPT,
                        "Single-chunk SHA-1 mismatch for ${filePlan.relPath}",
                        retryable = true,
                    )
                }
                writeSemaphore.acquire()
                try {
                    // Single open(O_CREAT|O_TRUNC) + write guarantees no stale trailing bytes while
                    // cutting cross-process Binder IPC round-trips in half.
                    retrySink { sink.writeTruncated(partPath, decoded) }
                } finally {
                    writeSemaphore.release()
                }
                val chunkBytes = chunk.uncompressedLength.toLong()
                bytesDoneCounter.addAndGet(chunkBytes)
                downloadedBytesCounter.addAndGet(chunkBytes)
                emitProgress(force = false)

                val renamed = retrySink { sink.rename(partPath, filePlan.relPath) }
                if (!renamed) {
                    throw SteamException(
                        SteamErrorCode.IO,
                        "Failed to rename $partPath -> ${filePlan.relPath}",
                        retryable = true,
                    )
                }
                onMaterialized(filePlan)
                return
            }

            val doneChunks = synchronized(completedChunksMap) {
                completedChunksMap.getOrPut(filePlan.relPath) { LinkedHashSet() }
            }
            val partStat = retrySink { sink.stat(partPath) }
            if (partStat == null) {
                synchronized(completedChunksMap) { doneChunks.clear() }
            } else if (synchronized(completedChunksMap) { doneChunks.isEmpty() } ||
                partStat.sizeBytes > filePlan.totalSize
            ) {
                synchronized(completedChunksMap) { doneChunks.clear() }
                retrySink { sink.delete(partPath, recursive = false) }
            }

            val remainingChunks = ArrayList<DepotChunkSpec>()
            synchronized(completedChunksMap) {
                for (chunk in filePlan.chunks) {
                    val chunkKey = chunkDoneKey(chunk)
                    if (chunkKey in doneChunks) {
                        bytesDoneCounter.addAndGet(chunk.uncompressedLength.toLong())
                    } else {
                        remainingChunks += chunk
                    }
                }
            }
            if (remainingChunks.size < filePlan.chunks.size) emitProgress(force = false)

            if (remainingChunks.isNotEmpty()) {
                val unsavedChunks = AtomicInteger(0)
                val lastSaveMs = AtomicLong(System.currentTimeMillis())

                fun markChunkComplete(chunk: DepotChunkSpec, downloaded: Boolean) {
                    val chunkKey = chunkDoneKey(chunk)
                    synchronized(completedChunksMap) {
                        doneChunks += chunkKey
                        val count = unsavedChunks.incrementAndGet()
                        val now = System.currentTimeMillis()
                        if (count >= CHUNK_CHECKPOINT_INTERVAL || now - lastSaveMs.get() >= CHUNK_CHECKPOINT_MS) {
                            checkpointStore.saveCompletedChunks(taskId, completedChunksMap)
                            unsavedChunks.set(0)
                            lastSaveMs.set(now)
                        }
                    }
                    val chunkBytes = chunk.uncompressedLength.toLong()
                    bytesDoneCounter.addAndGet(chunkBytes)
                    if (downloaded) downloadedBytesCounter.addAndGet(chunkBytes)
                    emitProgress(force = false)
                }

                val writeSession = retrySink { sink.openWriteSession(partPath) }
                val existingSize = if (existingStat != null && !existingStat.isDir) existingStat.sizeBytes else 0L
                val readSession = if (existingSize > 0L) {
                    runCatching { retrySink { sink.openReadSession(filePlan.relPath) } }.getOrNull()
                } else {
                    null
                }
                try {
                    fun materializeChunk(chunk: DepotChunkSpec) {
                        val reused = readSession != null &&
                            tryReuseExistingChunk(readSession, existingSize, writeSession, chunk)
                        if (reused) {
                            markChunkComplete(chunk, downloaded = false)
                        } else {
                            downloadAndWriteChunk(plan, writeSession, chunk)
                            markChunkComplete(chunk, downloaded = true)
                        }
                    }

                    if (remainingChunks.size <= 1 || maxConcurrentChunks <= 1) {
                        for (chunk in remainingChunks) {
                            checkpoint()
                            materializeChunk(chunk)
                        }
                    } else {
                        val inFlight = ArrayDeque<Future<Unit>>()
                        var firstError: Throwable? = null
                        try {
                            for (chunk in remainingChunks) {
                                checkpoint()
                                if (firstError != null) break
                                while (inFlight.size >= maxConcurrentChunks) {
                                    awaitOne(inFlight.removeFirst())
                                }
                                inFlight.addLast(
                                    chunkExecutor.submit<Unit> {
                                        checkpoint()
                                        materializeChunk(chunk)
                                    },
                                )
                            }
                            while (inFlight.isNotEmpty()) {
                                awaitOne(inFlight.removeFirst())
                            }
                        } catch (e: Throwable) {
                            firstError = e
                            cancelAndDrain(inFlight)
                            throw e
                        }
                    }
                } finally {
                    runCatching { readSession?.close() }
                    runCatching { writeSession.close() }
                    if (unsavedChunks.get() > 0) {
                        synchronized(completedChunksMap) {
                            runCatching { checkpointStore.saveCompletedChunks(taskId, completedChunksMap) }
                            unsavedChunks.set(0)
                        }
                    }
                }
            }

            fun finalizeMultiChunkFile() {
                checkpoint()
                if (filePlan.sha1Hash.isNotEmpty()) {
                    val stagedSha = retrySink { sink.computeSha1(partPath) }
                    if (stagedSha == null || !stagedSha.contentEquals(filePlan.sha1Hash)) {
                        retrySink { sink.delete(partPath, recursive = false) }
                        synchronized(completedChunksMap) {
                            doneChunks.clear()
                            checkpointStore.saveCompletedChunks(taskId, completedChunksMap)
                        }
                        throw SteamException(
                            SteamErrorCode.CORRUPT,
                            "Full-file SHA-1 mismatch for ${filePlan.relPath}",
                            retryable = true,
                        )
                    }
                }

                val renamed = retrySink { sink.rename(partPath, filePlan.relPath) }
                if (!renamed) {
                    throw SteamException(
                        SteamErrorCode.IO,
                        "Failed to rename $partPath -> ${filePlan.relPath}",
                        retryable = true,
                    )
                }
                synchronized(completedChunksMap) {
                    completedChunksMap.remove(filePlan.relPath)
                    checkpointStore.saveCompletedChunks(taskId, completedChunksMap)
                }
                onMaterialized(filePlan)
            }

            if (verifyQueue != null) {
                verifyQueue.addLast(verifyExecutor.submit<Unit> { finalizeMultiChunkFile() })
            } else {
                finalizeMultiChunkFile()
            }
        }

        private fun tryReuseExistingChunk(
            readSession: DepotReadSession,
            existingSize: Long,
            writeSession: DepotWriteSession,
            chunk: DepotChunkSpec,
        ): Boolean {
            if (chunk.uncompressedLength <= 0 || chunk.offset < 0L) return false
            if (chunk.offset + chunk.uncompressedLength > existingSize) return false
            val candidate = runCatching { readSession.readAt(chunk.offset, chunk.uncompressedLength) }.getOrNull()
                ?: return false
            if (SteamChunkCodec.adler32(candidate) != chunk.checksumAdler32) return false
            if (!SteamChunkCodec.sha1(candidate).contentEquals(chunk.chunkIdSha1)) return false
            writeSemaphore.acquire()
            try {
                writeSession.writeAt(chunk.offset, candidate)
            } finally {
                writeSemaphore.release()
            }
            return true
        }

        private fun buildNextFilesByDepot(
            branch: SteamBranchSpec,
            processedPlans: List<DepotDownloadPlan>,
            mergedFiles: List<Pair<DepotDownloadPlan, DepotFilePlan>>,
            previousFilesByDepot: Map<Int, Set<String>>,
        ): Map<Int, Set<String>> {
            val processedIds = processedPlans.mapTo(HashSet()) { it.depotId }
            val byDepot = LinkedHashMap<Int, LinkedHashSet<String>>()
            for ((plan, filePlan) in mergedFiles) {
                byDepot.getOrPut(plan.depotId) { LinkedHashSet() }.add(filePlan.relPath)
            }
            for (depot in branch.depots) {
                if (depot.depotId !in processedIds) {
                    val carried = previousFilesByDepot[depot.depotId]
                    if (!carried.isNullOrEmpty()) {
                        byDepot.getOrPut(depot.depotId) { LinkedHashSet() }.addAll(carried)
                    }
                }
            }
            return byDepot
        }

        private fun pruneObsoleteManifestFiles(
            previousFilesByDepot: Map<Int, Set<String>>,
            nextFilesByDepot: Map<Int, Set<String>>,
        ) {
            val activeLower = HashSet<String>()
            for (files in nextFilesByDepot.values) {
                for (path in files) activeLower += path.lowercase(Locale.ROOT)
            }
            val prunedDirs = LinkedHashSet<String>()
            var deletedCount = 0
            for (files in previousFilesByDepot.values) {
                for (oldRel in files) {
                    if (EXCLUDE_PREFIXES.any { oldRel == it || oldRel.startsWith("$it/") || oldRel.startsWith(it) }) {
                        continue
                    }
                    if (oldRel.lowercase(Locale.ROOT) in activeLower) continue
                    val deleted = runCatching {
                        retrySink { sink.delete(oldRel, recursive = false) }
                    }.getOrDefault(false)
                    if (deleted) {
                        deletedCount++
                        var dir = oldRel.substringBeforeLast('/', missingDelimiterValue = "")
                        while (dir.isNotEmpty()) {
                            prunedDirs += dir
                            dir = dir.substringBeforeLast('/', missingDelimiterValue = "")
                        }
                    }
                }
            }
            // Remove now-empty directories deepest-first (non-recursive delete fails safely if non-empty).
            for (dir in prunedDirs.sortedByDescending { it.count { c -> c == '/' } }) {
                runCatching { retrySink { sink.delete(dir, recursive = false) } }
            }
            if (deletedCount > 0) {
                Log.i(TAG, "Pruned $deletedCount obsolete manifest file(s) during update of app ${game.appId}")
            }
        }

        private fun downloadAndWriteChunk(
            plan: DepotDownloadPlan,
            writeSession: DepotWriteSession,
            chunk: DepotChunkSpec,
        ) {
            checkpoint()
            val decoded = depotSource.downloadChunk(plan, chunk) { cancelled || Thread.currentThread().isInterrupted }
            checkpoint()
            writeSemaphore.acquire()
            try {
                writeSession.writeAt(chunk.offset, decoded)
            } finally {
                writeSemaphore.release()
            }
        }

        private fun cancelAndDrain(futures: Iterable<Future<Unit>>) {
            futures.forEach { it.cancel(true) }
            // Drain cancelled workers before finally closes writeSession/readSession so no worker
            // writes to a closed descriptor; workers honor isCancelled and exit promptly.
            for (f in futures) {
                runCatching { f.get(WORKER_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            }
        }

        private fun awaitOne(f: Future<Unit>) {
            try {
                f.get()
            } catch (e: Throwable) {
                throw unwrapDepotCause(e)
            }
        }

        private fun collectParentDirs(relPath: String, out: MutableSet<String>) {
            var idx = relPath.indexOf('/')
            while (idx > 0) {
                out += relPath.substring(0, idx)
                idx = relPath.indexOf('/', idx + 1)
            }
        }

        private fun checkpoint() {
            var waited = false
            while (true) {
                var done = false
                val transition = lock.withLock {
                    if (cancelled) throw CancellationException("Download cancelled")
                    if (!sinkGone && !paused) {
                        if (waited) resetSpeedWindow()
                        done = true
                    }
                    computeStatusTransitionLocked()
                }
                notifyTransition(transition)
                if (done) return
                lock.withLock {
                    if (cancelled) throw CancellationException("Download cancelled")
                    if (!sinkGone && !paused) return@withLock
                    waited = true
                    changed.await()
                }
            }
        }

        private fun <T> retrySink(block: () -> T): T {
            while (true) {
                checkpoint()
                try {
                    return block()
                } catch (_: SinkDisconnectedException) {
                    awaitSinkReconnect()
                }
            }
        }

        private fun awaitSinkReconnect() {
            val entered = lock.withLock {
                if (cancelled) throw CancellationException("Download cancelled")
                sinkGone = true
                computeStatusTransitionLocked()
            }
            notifyTransition(entered)
            checkpoint()
        }

        private fun resetSpeedWindow() {
            val now = System.currentTimeMillis()
            val cur = downloadedBytesCounter.get()
            synchronized(speedLock) {
                speedSamples.clear()
                speedSamples.addLast(now to cur)
            }
        }

        private fun emitProgress(force: Boolean) {
            val now = System.currentTimeMillis()
            if (!force) {
                val prev = lastProgressEmitMs.get()
                if (now - prev < PROGRESS_EMIT_INTERVAL_MS || !lastProgressEmitMs.compareAndSet(prev, now)) {
                    return
                }
            } else {
                lastProgressEmitMs.set(now)
            }

            val doneB = bytesDoneCounter.get()
            val totalB = bytesTotal
            val doneF = filesDoneCounter.get()
            val totalF = filesTotal
            val clampedB = if (totalB > 0L) doneB.coerceAtMost(totalB) else doneB
            val clampedF = if (totalF > 0) doneF.coerceAtMost(totalF) else doneF

            val dlBytes = downloadedBytesCounter.get()
            val speed = synchronized(speedLock) {
                speedSamples.addLast(now to dlBytes)
                while (speedSamples.size > 2 && now - speedSamples[1].first >= SPEED_WINDOW_MS) {
                    speedSamples.removeFirst()
                }
                val oldest = speedSamples.first()
                val elapsedMs = (now - oldest.first).coerceAtLeast(1L)
                val deltaB = (dlBytes - oldest.second).coerceAtLeast(0L)
                if (elapsedMs >= 400L) (deltaB * 1000L) / elapsedMs else 0L
            }
            val eta = if (speed > 0L && totalB > clampedB) {
                ((totalB - clampedB) / speed).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else {
                -1
            }

            val progress = DepotDownloadProgress(
                bytesDone = clampedB,
                bytesTotal = totalB,
                filesDone = clampedF,
                filesTotal = totalF,
                speedBps = speed,
                etaSeconds = eta,
            )
            val l = lock.withLock { listener }
            l.onProgress(progress)
        }

        private fun completeSuccessfully(
            targets: List<SteamLaunchTarget>,
            sizeBytes: Long,
            installedDlcIds: Set<Int>,
            installedFilesByDepot: Map<Int, Set<String>>,
        ) {
            bytesDoneCounter.set(bytesTotal)
            filesDoneCounter.set(filesTotal)
            emitProgress(force = true)
            val l = lock.withLock {
                terminal = true
                status = DepotDownloadStatus.DONE
                listener
            }
            endDownloadOnce()
            l.onComplete(
                DepotDownloadResult(
                    appId = game.appId,
                    branchName = branch.name,
                    buildToken = branch.buildToken,
                    sizeBytes = sizeBytes,
                    launchTargets = targets,
                    installedDlcIds = installedDlcIds,
                    installedFilesByDepot = installedFilesByDepot,
                ),
            )
        }

        private fun finishCancelled() {
            val l = lock.withLock {
                if (terminal) return
                terminal = true
                status = DepotDownloadStatus.CANCELLED
                listener
            }
            checkpointStore.clearChunkState(taskId)
            endDownloadOnce()
            l.onCancelled()
        }

        private fun finishFailed(err: SteamException) {
            val l = lock.withLock {
                if (terminal) return
                terminal = true
                status = DepotDownloadStatus.FAILED
                listener
            }
            endDownloadOnce()
            l.onFailed(err)
        }

        private fun setBaseStatus(next: DepotDownloadStatus) {
            val transition = lock.withLock {
                baseStatus = next
                computeStatusTransitionLocked(forceEmit = (next == DepotDownloadStatus.QUEUED))
            }
            notifyTransition(transition)
        }

        private fun computeStatusTransitionLocked(
            forceEmit: Boolean = false,
        ): Pair<DepotDownloadStatus, DepotDownloadListener>? {
            if (terminal) return null
            val desired = when {
                cancelled -> DepotDownloadStatus.CANCELLED
                sinkGone -> DepotDownloadStatus.WAITING_SINK
                paused -> DepotDownloadStatus.PAUSED
                else -> baseStatus
            }
            if (!forceEmit && desired == status) return null
            status = desired
            return desired to listener
        }

        private fun notifyTransition(transition: Pair<DepotDownloadStatus, DepotDownloadListener>?) {
            if (transition != null) {
                transition.second.onStatus(transition.first)
            }
        }
    }

    internal data class MergedDepotTree(
        val regularFiles: List<Pair<DepotDownloadPlan, DepotFilePlan>>,
        val directories: Set<String>,
    )

    companion object {
        private const val TAG = "SteamDepotDownloader"
        const val STAGING_ROOT = ".depotcore-staging"
        private val EXCLUDE_PREFIXES = setOf(STAGING_ROOT, ".amphora-")
        private const val MAX_CONCURRENT_SMALL_FILES = 16
        private const val MAX_PENDING_VERIFIES = 2
        private const val CHUNK_CHECKPOINT_INTERVAL = 24
        private const val CHUNK_CHECKPOINT_MS = 4_000L

        internal fun chunkDoneKey(chunk: DepotChunkSpec): String =
            "${chunk.offset}:${SteamChunkCodec.hex(chunk.chunkIdSha1)}"
        private const val PROGRESS_EMIT_INTERVAL_MS = 250L
        private const val SPEED_WINDOW_MS = 4_000L
        private const val WORKER_DRAIN_TIMEOUT_MS = 3_000L

        /**
         * Merges files and directories across multiple depots using case-insensitive Windows semantics:
         * - Directory segments are canonicalized to the first seen casing so `Data/a.pak` and
         *   `data/b.pak` share one `Data/` directory on case-sensitive Linux/Android filesystems.
         * - Conflicting regular files (`Data/foo.pak` vs `data/FOO.pak`) collapse to a single entry
         *   with the later depot winning (matching Steam/Windows overwrite semantics).
         */
        internal fun mergePlansCaseInsensitive(plans: List<DepotDownloadPlan>): MergedDepotTree {
            val canonicalDirByLower = LinkedHashMap<String, String>()
            val mergedFilesByLower = LinkedHashMap<String, Pair<DepotDownloadPlan, DepotFilePlan>>()
            val explicitDirs = LinkedHashSet<String>()

            fun canonicalizePath(relPath: String, isDir: Boolean): String {
                val segments = relPath.split('/').filter { it.isNotEmpty() }
                if (segments.isEmpty()) return relPath
                val dirCount = if (isDir) segments.size else segments.size - 1
                val out = ArrayList<String>(segments.size)
                val lowerPrefix = StringBuilder()
                for (i in 0 until dirCount) {
                    val seg = segments[i]
                    if (i > 0) lowerPrefix.append('/')
                    lowerPrefix.append(seg.lowercase(Locale.ROOT))
                    val lowerKey = lowerPrefix.toString()
                    val existingDir = canonicalDirByLower[lowerKey]
                    if (existingDir != null) {
                        out.clear()
                        out.addAll(existingDir.split('/'))
                    } else {
                        out += seg
                        canonicalDirByLower[lowerKey] = out.joinToString("/")
                    }
                }
                if (!isDir) {
                    out += segments.last()
                }
                return out.joinToString("/")
            }

            for (plan in plans) {
                for (f in plan.files) {
                    if (f.isSymlink) continue
                    if (f.isDirectory) {
                        explicitDirs += canonicalizePath(f.relPath, isDir = true)
                    } else {
                        val canonPath = canonicalizePath(f.relPath, isDir = false)
                        val lowerKey = canonPath.lowercase(Locale.ROOT)
                        val existing = mergedFilesByLower[lowerKey]
                        // Preserve first-seen filename casing if overwriting an existing entry so no
                        // stale sibling remains on case-sensitive filesystems.
                        val finalPath = existing?.second?.relPath ?: canonPath
                        val normalizedPlan = if (finalPath == f.relPath) f else f.copy(relPath = finalPath)
                        mergedFilesByLower[lowerKey] = plan to normalizedPlan
                    }
                }
            }

            return MergedDepotTree(
                regularFiles = mergedFilesByLower.values.toList(),
                directories = explicitDirs,
            )
        }
    }
}
