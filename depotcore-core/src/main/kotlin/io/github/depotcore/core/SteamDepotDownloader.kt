package io.github.depotcore.core

import android.util.Log
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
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
 * - Global transfer pipeline: chunk downloads stay saturated across file boundaries, a dedicated
 *   lane overlaps latency-bound small files with large transfers, and full-file SHA-1
 *   verification/rename runs asynchronously (reported as VERIFYING once downloads finish).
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
    private val maxConcurrentChunks: Int = 8,
    private val maxWritePermits: Int = Runtime.getRuntime().availableProcessors().coerceIn(4, 8),
    /**
     * Upper bound of concurrently processed <=1-chunk files. Effective concurrency is also capped by the
     * spare threads of [chunkExecutor] beyond the chunk and prepare lanes when it is a [ThreadPoolExecutor],
     * so size that pool to roughly `maxConcurrentChunks + MAX_PREPARES_AHEAD + maxConcurrentSmallFiles` threads.
     */
    private val maxConcurrentSmallFiles: Int = DEFAULT_CONCURRENT_SMALL_FILES,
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
        private val unsavedChunks = AtomicInteger(0)
        private val lastChunkSaveMs = AtomicLong(0L)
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

                unsavedChunks.set(0)
                lastChunkSaveMs.set(System.currentTimeMillis())
                if (maxConcurrentChunks <= 1) {
                    for ((plan, filePlan) in regularFiles) {
                        checkpoint()
                        processFileSerially(
                            plan = plan,
                            filePlan = filePlan,
                            completedChunksMap = completedChunksMap,
                            existingFilesLower = existingFilesLower,
                            onMaterialized = ::recordMaterialized,
                        )
                    }
                } else {
                    runTransferPipeline(
                        regularFiles = regularFiles,
                        completedChunksMap = completedChunksMap,
                        existingFilesLower = existingFilesLower,
                        onMaterialized = ::recordMaterialized,
                    )
                }
                enterFinalizing()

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

        /**
         * Global transfer pipeline that keeps [maxConcurrentChunks] chunk downloads in flight across
         * file boundaries instead of draining every file before starting the next one.
         *
         * Three lanes share [chunkExecutor] and are coordinated from this (task) thread only:
         * - PREPARE: up to [MAX_PREPARES_AHEAD] multi-chunk files (largest first) are skip-checked and
         *   opened off-thread while earlier files still have chunks in flight.
         * - CHUNK: chunks of prepared files are submitted in file order, so files complete roughly in
         *   order and at most ~2x [maxConcurrentChunks] write sessions are open at once.
         * - SMALL_FILE: latency-bound <=1-chunk files run in parallel from the start so they overlap
         *   large transfers instead of forming a slow tail phase, and borrow idle chunk slots once no
         *   chunk work is left.
         *
         * Each multi-chunk file is closed and handed to [verifyExecutor] for its SHA-1 + rename exactly
         * once, after its last chunk lands.
         */
        private fun runTransferPipeline(
            regularFiles: List<Pair<DepotDownloadPlan, DepotFilePlan>>,
            completedChunksMap: MutableMap<String, MutableSet<String>>,
            existingFilesLower: Set<String>,
            onMaterialized: (DepotFilePlan) -> Unit,
        ) {
            val (smallFilesRaw, multiChunkRaw) = regularFiles.partition { it.second.chunks.size <= 1 }
            val pendingPrepares = ArrayDeque(multiChunkRaw.sortedByDescending { it.second.totalSize })
            val pendingSmallFiles = ArrayDeque(smallFilesRaw.sortedByDescending { it.second.totalSize })
            val smallFileLimit = smallFileConcurrency()

            val completion = ExecutorCompletionService<PipelineOutcome>(chunkExecutor)
            val inFlight = HashSet<Future<PipelineOutcome>>()
            val ready = ArrayDeque<FileTransfer>()
            val openTransfers: MutableSet<FileTransfer> = ConcurrentHashMap.newKeySet()
            val pendingVerifies = ArrayDeque<Future<Unit>>()
            val aborted = AtomicBoolean(false)
            var queuedChunks = 0
            var chunksInFlight = 0
            var preparesInFlight = 0
            var smallFilesInFlight = 0

            fun release(transfer: FileTransfer) {
                if (openTransfers.remove(transfer)) closeTransfer(transfer)
            }

            fun submit(lane: PipelineLane, block: () -> FileTransfer?) {
                inFlight += completion.submit(
                    Callable {
                        checkpoint()
                        PipelineOutcome(lane, block())
                    },
                )
            }

            fun finishTransfer(transfer: FileTransfer) {
                release(transfer)
                pendingVerifies.addLast(
                    verifyExecutor.submit<Unit> {
                        finalizeMultiChunkFile(transfer, completedChunksMap, onMaterialized)
                    },
                )
                reapFinished(pendingVerifies)
                while (pendingVerifies.size > MAX_PENDING_VERIFIES) {
                    awaitOne(pendingVerifies.removeFirst())
                }
            }

            try {
                while (true) {
                    checkpoint()
                    while (chunksInFlight < maxConcurrentChunks && ready.isNotEmpty()) {
                        val transfer = ready.first()
                        val chunk = transfer.remainingChunks[transfer.nextChunk++]
                        if (transfer.nextChunk == transfer.remainingChunks.size) ready.removeFirst()
                        transfer.outstanding++
                        queuedChunks--
                        chunksInFlight++
                        submit(PipelineLane.CHUNK) {
                            materializeChunk(transfer, chunk, completedChunksMap)
                            transfer
                        }
                    }
                    while (preparesInFlight < MAX_PREPARES_AHEAD &&
                        queuedChunks < maxConcurrentChunks &&
                        pendingPrepares.isNotEmpty()
                    ) {
                        val (plan, filePlan) = pendingPrepares.removeFirst()
                        preparesInFlight++
                        submit(PipelineLane.PREPARE) {
                            prepareMultiChunkFile(
                                plan,
                                filePlan,
                                completedChunksMap,
                                existingFilesLower,
                                onMaterialized,
                            )
                                ?.also { transfer ->
                                    openTransfers += transfer
                                    if (aborted.get()) {
                                        release(transfer)
                                        throw CancellationException("Transfer pipeline aborted")
                                    }
                                }
                        }
                    }
                    // Once no chunk work is left to schedule, small files also borrow idle chunk slots.
                    val smallFileCap = if (ready.isEmpty() && pendingPrepares.isEmpty() && preparesInFlight == 0) {
                        smallFileLimit + maxConcurrentChunks - chunksInFlight
                    } else {
                        smallFileLimit
                    }
                    while (smallFilesInFlight < smallFileCap && pendingSmallFiles.isNotEmpty()) {
                        val (plan, filePlan) = pendingSmallFiles.removeFirst()
                        smallFilesInFlight++
                        submit(PipelineLane.SMALL_FILE) {
                            processSmallFile(plan, filePlan, existingFilesLower, onMaterialized)
                            null
                        }
                    }
                    if (inFlight.isEmpty()) break

                    val done = completion.take()
                    inFlight -= done
                    val outcome = try {
                        done.get()
                    } catch (e: Throwable) {
                        throw unwrapDepotCause(e)
                    }
                    when (outcome.lane) {
                        PipelineLane.PREPARE -> {
                            preparesInFlight--
                            val transfer = outcome.transfer
                            if (transfer != null) {
                                if (transfer.remainingChunks.isEmpty()) {
                                    finishTransfer(transfer)
                                } else {
                                    ready.addLast(transfer)
                                    queuedChunks += transfer.remainingChunks.size
                                }
                            }
                        }
                        PipelineLane.CHUNK -> {
                            chunksInFlight--
                            val transfer = checkNotNull(outcome.transfer)
                            transfer.outstanding--
                            if (transfer.outstanding == 0 && transfer.nextChunk == transfer.remainingChunks.size) {
                                finishTransfer(transfer)
                            }
                        }
                        PipelineLane.SMALL_FILE -> smallFilesInFlight--
                    }
                    reapFinished(pendingVerifies)
                }

                // Every chunk is on disk; only full-file SHA-1 verification and renames remain.
                enterFinalizing()
                while (pendingVerifies.isNotEmpty()) {
                    awaitOne(pendingVerifies.removeFirst())
                }
            } catch (e: Throwable) {
                aborted.set(true)
                cancelAndDrain(inFlight)
                cancelAndDrain(pendingVerifies)
                for (transfer in openTransfers.toList()) {
                    runCatching { release(transfer) }
                }
                runCatching { flushChunkCheckpoint(completedChunksMap) }
                throw e
            }
        }

        private fun processFileSerially(
            plan: DepotDownloadPlan,
            filePlan: DepotFilePlan,
            completedChunksMap: MutableMap<String, MutableSet<String>>,
            existingFilesLower: Set<String>,
            onMaterialized: (DepotFilePlan) -> Unit,
        ) {
            if (filePlan.chunks.size <= 1) {
                processSmallFile(plan, filePlan, existingFilesLower, onMaterialized)
                return
            }
            val transfer = prepareMultiChunkFile(plan, filePlan, completedChunksMap, existingFilesLower, onMaterialized)
                ?: return
            try {
                for (chunk in transfer.remainingChunks) {
                    checkpoint()
                    materializeChunk(transfer, chunk, completedChunksMap)
                }
            } finally {
                closeTransfer(transfer)
                runCatching { flushChunkCheckpoint(completedChunksMap) }
            }
            finalizeMultiChunkFile(transfer, completedChunksMap, onMaterialized)
        }

        private fun statIfMayExist(filePlan: DepotFilePlan, existingFilesLower: Set<String>): DepotFileStat? =
            if (filePlan.relPath.lowercase(Locale.ROOT) in existingFilesLower) {
                retrySink { sink.stat(filePlan.relPath) }
            } else {
                null
            }

        /**
         * Materializes empty files and skips files already present with matching size and SHA-1
         * (convergent / verify / delta). Returns true when [filePlan] needs no download.
         */
        private fun tryMaterializeWithoutDownload(
            filePlan: DepotFilePlan,
            existingStat: DepotFileStat?,
            onMaterialized: (DepotFilePlan) -> Unit,
        ): Boolean {
            if (filePlan.totalSize == 0L || filePlan.chunks.isEmpty()) {
                if (existingStat == null || existingStat.isDir || existingStat.sizeBytes != 0L) {
                    retrySink { sink.createEmptyFile(filePlan.relPath) }
                }
                onMaterialized(filePlan)
                return true
            }
            if (existingStat != null && !existingStat.isDir && existingStat.sizeBytes == filePlan.totalSize) {
                val existingSha = retrySink { sink.computeSha1(filePlan.relPath) }
                if (existingSha != null && existingSha.contentEquals(filePlan.sha1Hash)) {
                    bytesDoneCounter.addAndGet(filePlan.totalSize)
                    onMaterialized(filePlan)
                    return true
                }
            }
            return false
        }

        /** Empty or single-chunk file: verify SHA-1 in memory, write truncated .part in one step. */
        private fun processSmallFile(
            plan: DepotDownloadPlan,
            filePlan: DepotFilePlan,
            existingFilesLower: Set<String>,
            onMaterialized: (DepotFilePlan) -> Unit,
        ) {
            val existingStat = statIfMayExist(filePlan, existingFilesLower)
            if (tryMaterializeWithoutDownload(filePlan, existingStat, onMaterialized)) return

            val partPath = "$STAGING_ROOT/${filePlan.relPath}.part"
            val chunk = filePlan.chunks.single()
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
        }

        /**
         * Resolves resumable chunk state for a multi-chunk file and opens its staged `.part` write
         * session. Returns null when the file was materialized without any download.
         */
        private fun prepareMultiChunkFile(
            plan: DepotDownloadPlan,
            filePlan: DepotFilePlan,
            completedChunksMap: MutableMap<String, MutableSet<String>>,
            existingFilesLower: Set<String>,
            onMaterialized: (DepotFilePlan) -> Unit,
        ): FileTransfer? {
            val existingStat = statIfMayExist(filePlan, existingFilesLower)
            if (tryMaterializeWithoutDownload(filePlan, existingStat, onMaterialized)) return null

            val partPath = "$STAGING_ROOT/${filePlan.relPath}.part"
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
            if (remainingChunks.isEmpty()) {
                return FileTransfer(plan, filePlan, partPath, doneChunks, remainingChunks, null, null, 0L)
            }

            val writeSession = retrySink { sink.openWriteSession(partPath) }
            val existingSize = if (existingStat != null && !existingStat.isDir) existingStat.sizeBytes else 0L
            val readSession = if (existingSize > 0L) {
                runCatching { retrySink { sink.openReadSession(filePlan.relPath) } }.getOrNull()
            } else {
                null
            }
            return FileTransfer(
                plan,
                filePlan,
                partPath,
                doneChunks,
                remainingChunks,
                writeSession,
                readSession,
                existingSize,
            )
        }

        private fun materializeChunk(
            transfer: FileTransfer,
            chunk: DepotChunkSpec,
            completedChunksMap: MutableMap<String, MutableSet<String>>,
        ) {
            val writeSession = checkNotNull(transfer.writeSession)
            val readSession = transfer.readSession
            val reused = readSession != null &&
                tryReuseExistingChunk(readSession, transfer.existingSize, writeSession, chunk)
            if (!reused) downloadAndWriteChunk(transfer.plan, writeSession, chunk)

            synchronized(completedChunksMap) {
                transfer.doneChunks += chunkDoneKey(chunk)
                val count = unsavedChunks.incrementAndGet()
                val now = System.currentTimeMillis()
                if (count >= CHUNK_CHECKPOINT_INTERVAL || now - lastChunkSaveMs.get() >= CHUNK_CHECKPOINT_MS) {
                    checkpointStore.saveCompletedChunks(taskId, completedChunksMap)
                    unsavedChunks.set(0)
                    lastChunkSaveMs.set(now)
                }
            }
            val chunkBytes = chunk.uncompressedLength.toLong()
            bytesDoneCounter.addAndGet(chunkBytes)
            if (!reused) downloadedBytesCounter.addAndGet(chunkBytes)
            emitProgress(force = false)
        }

        private fun closeTransfer(transfer: FileTransfer) {
            runCatching { transfer.readSession?.close() }
            runCatching { transfer.writeSession?.close() }
        }

        private fun flushChunkCheckpoint(completedChunksMap: MutableMap<String, MutableSet<String>>) {
            synchronized(completedChunksMap) {
                if (unsavedChunks.get() > 0) {
                    checkpointStore.saveCompletedChunks(taskId, completedChunksMap)
                    unsavedChunks.set(0)
                    lastChunkSaveMs.set(System.currentTimeMillis())
                }
            }
        }

        private fun finalizeMultiChunkFile(
            transfer: FileTransfer,
            completedChunksMap: MutableMap<String, MutableSet<String>>,
            onMaterialized: (DepotFilePlan) -> Unit,
        ) {
            val filePlan = transfer.filePlan
            val partPath = transfer.partPath
            checkpoint()
            if (filePlan.sha1Hash.isNotEmpty()) {
                val stagedSha = retrySink { sink.computeSha1(partPath) }
                if (stagedSha == null || !stagedSha.contentEquals(filePlan.sha1Hash)) {
                    retrySink { sink.delete(partPath, recursive = false) }
                    synchronized(completedChunksMap) {
                        transfer.doneChunks.clear()
                        checkpointStore.saveCompletedChunks(taskId, completedChunksMap)
                        unsavedChunks.set(0)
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
            // A stale entry left by a crash before the next periodic save is harmless: the renamed file
            // passes the SHA-1 skip check and a missing .part resets its chunk state on resume.
            synchronized(completedChunksMap) {
                if (completedChunksMap.remove(filePlan.relPath) != null) unsavedChunks.incrementAndGet()
            }
            onMaterialized(filePlan)
        }

        /** Switches the base phase to VERIFYING once downloads are done but finalization still runs. */
        private fun enterFinalizing() {
            if (baseStatus == DepotDownloadStatus.VERIFYING) return
            setBaseStatus(DepotDownloadStatus.VERIFYING)
            emitProgress(force = true)
        }

        private fun smallFileConcurrency(): Int {
            val spareThreads = (chunkExecutor as? ThreadPoolExecutor)?.let {
                it.maximumPoolSize.toLong() - maxConcurrentChunks - MAX_PREPARES_AHEAD
            }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: Int.MAX_VALUE
            return minOf(maxConcurrentSmallFiles, spareThreads).coerceAtLeast(MIN_CONCURRENT_SMALL_FILES)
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

        private fun cancelAndDrain(futures: Iterable<Future<*>>) {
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

        /** Removes completed futures without blocking, rethrowing the first failure. */
        private fun reapFinished(futures: ArrayDeque<Future<Unit>>) {
            val it = futures.iterator()
            while (it.hasNext()) {
                val f = it.next()
                if (f.isDone) {
                    it.remove()
                    awaitOne(f)
                }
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

    private enum class PipelineLane { PREPARE, CHUNK, SMALL_FILE }

    private class PipelineOutcome(val lane: PipelineLane, val transfer: FileTransfer?)

    /** Staged multi-chunk file shared by its chunk workers; scheduling fields are coordinator-only. */
    private class FileTransfer(
        val plan: DepotDownloadPlan,
        val filePlan: DepotFilePlan,
        val partPath: String,
        val doneChunks: MutableSet<String>,
        val remainingChunks: List<DepotChunkSpec>,
        val writeSession: DepotWriteSession?,
        val readSession: DepotReadSession?,
        val existingSize: Long,
    ) {
        var nextChunk = 0
        var outstanding = 0
    }

    internal data class MergedDepotTree(
        val regularFiles: List<Pair<DepotDownloadPlan, DepotFilePlan>>,
        val directories: Set<String>,
    )

    companion object {
        private const val TAG = "SteamDepotDownloader"
        const val STAGING_ROOT = ".depotcore-staging"
        private val EXCLUDE_PREFIXES = setOf(STAGING_ROOT, ".amphora-")
        private const val DEFAULT_CONCURRENT_SMALL_FILES = 8
        private const val MIN_CONCURRENT_SMALL_FILES = 2
        private const val MAX_PREPARES_AHEAD = 2
        private const val MAX_PENDING_VERIFIES = 64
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
