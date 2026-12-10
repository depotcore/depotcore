package io.github.depotcore.amphora

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import build.amphora.plugin.CompatTier
import build.amphora.plugin.ControllerSupport
import build.amphora.plugin.FileBroker
import build.amphora.plugin.FileListPage
import build.amphora.plugin.FileStat
import build.amphora.plugin.IFileBroker
import build.amphora.plugin.IInstallCallback
import build.amphora.plugin.InstallAction
import build.amphora.plugin.InstallCallback
import build.amphora.plugin.InstallProgress
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.InstallState
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.SourceGame
import io.github.depotcore.core.DepotChunkSpec
import io.github.depotcore.core.DepotDownloadPlan
import io.github.depotcore.core.DepotFilePlan
import io.github.depotcore.core.DepotFileSink
import io.github.depotcore.core.LocalDirectoryFileSink
import io.github.depotcore.core.SinkDisconnectedException
import io.github.depotcore.core.SteamArtworkUrls
import io.github.depotcore.core.SteamBinaryArch
import io.github.depotcore.core.SteamBranchSpec
import io.github.depotcore.core.SteamChunkCodec
import io.github.depotcore.core.SteamCompatTier
import io.github.depotcore.core.SteamControllerSupport
import io.github.depotcore.core.SteamDepotDownloader
import io.github.depotcore.core.SteamDepotSource
import io.github.depotcore.core.SteamDepotSpec
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.core.SteamLaunchEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SteamPluginTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun mapperPreservesOwnedAndPriceSeparatelyFromUnsupported() {
        val storeItem = SteamGameRecord(
            appId = 1091500,
            title = "Cyberpunk 2077",
            developer = "CD PROJEKT RED",
            publisher = null,
            summary = null,
            changeNumber = 0,
            owned = false,
            isFreeToPlay = false,
            priceDisplay = "USD 59.99",
            hasWindowsSupport = true,
            unsupportedAntiCheat = null,
            branches = emptyList(),
            launchEntries = emptyList(),
            artwork = SteamArtworkUrls(emptyList(), emptyList(), emptyList()),
            compatTier = SteamCompatTier.PLAYABLE,
            compatNote = "Lower graphics settings recommended",
            controllerSupport = SteamControllerSupport.FULL,
            preferDirectTouch = false,
        )
        val summary = SteamPluginMappers.toSummary(storeItem, "no win") { "AC: $it" }
        assertNull(summary.unsupportedReason)
        assertFalse(summary.owned)
        assertEquals("USD 59.99", summary.priceLabel)
        assertEquals(CompatTier.PLAYABLE, summary.compatTier)
        assertEquals("Lower graphics settings recommended", summary.compatNote)
        assertEquals(ControllerSupport.FULL, summary.controllerSupport)
        assertFalse(summary.preferDirectTouch)
    }

    @Test
    fun catalogSlicerEnforces64KbCapWithoutDuplicates() {
        val bigSummary = "x".repeat(1200)
        val items = (1..80).map { i ->
            SourceGame().apply {
                sourceGameId = i.toString()
                title = "Steam Title #$i"
                developer = "Studio $i"
                summary = bigSummary
                storeUrl = "https://store.steampowered.com/app/$i"
            }
        }
        val seen = LinkedHashSet<String>()
        var token: String? = null
        var pages = 0
        while (true) {
            val page = CatalogSlicer.slice(items, token, 50)
            pages++
            assertTrue(page.games.isNotEmpty())
            val estBytes = 128 + page.games.sumOf { CatalogSlicer.estimateBytes(it) }
            assertTrue("Estimated bytes $estBytes exceeded 64 KB", estBytes <= 64 * 1024)
            for (g in page.games) {
                assertTrue("Duplicate id ${g.sourceGameId}", seen.add(g.sourceGameId))
            }
            token = page.nextPageToken
            if (token == null) break
        }
        assertEquals(80, seen.size)
        assertTrue("Expected multi-page split for large items", pages >= 3)
    }

    @Test
    fun coordinatorFreshInstallDeltaVerifyResumeAndCrossUidIsolation() {
        val gameDir = tmp.newFolder("game-root")
        val storeFile = File(tmp.newFolder("plugin-data"), "installs.json")
        val exeBytes = "MZ\u0000\u0000fake-windows-binary-v1".repeat(200).toByteArray(Charsets.UTF_8)
        val dataBytes = "LEVEL_DATA_V1_".repeat(300).toByteArray(Charsets.UTF_8)

        val depot1V1 = buildMockDepotPlan(1001, 1000, 10L, mapOf("bin/game.exe" to exeBytes), 1024)
        val depot2V1 = buildMockDepotPlan(1002, 1000, 20L, mapOf("assets/pack.dat" to dataBytes), 1024)

        val source = FakeDepotSource(mapOf((1001 to 10L) to depot1V1, (1002 to 20L) to depot2V1))
        val branchV1 = SteamBranchSpec(
            name = "public",
            buildId = "100",
            isDefault = true,
            depots = listOf(
                SteamDepotSpec(1001, 1000, 10L, exeBytes.size.toLong(), exeBytes.size.toLong()),
                SteamDepotSpec(1002, 1000, 20L, dataBytes.size.toLong(), dataBytes.size.toLong()),
            ),
        )
        val gameV1 = mockGame(1000, "Test Steam Game", branchV1, "bin/game.exe", "bin")
            .copy(ownedDlcIds = setOf(401920, 570660))

        val taskExec = Executors.newCachedThreadPool()
        val chunkExec = Executors.newFixedThreadPool(4)
        val store = SteamInstallStore(storeFile)
        val downloader = SteamDepotDownloader(taskExec, chunkExec, source, store, maxConcurrentChunks = 4)
        val coordinator = AmphoraInstallCoordinator(
            downloader = downloader,
            store = store,
            gameLookup = { _, _ -> gameV1 },
            message = { "err:$it" },
            sinkFactory = ::localSinkAdapter,
        )

        try {
            val broker = LocalBroker(gameDir)
            val cb = RecordingCallback()
            val installId = coordinator.start(
                callerUid = 10100,
                game = gameV1,
                branch = branchV1,
                req = InstallRequest().apply {
                    sourceGameId = "1000"
                    variantId = "public"
                    locale = "en-US"
                },
                sink = FileBroker(broker),
                cb = cb.callback,
            )

            val done = cb.awaitTerminal()
            assertEquals(InstallState.STATUS_DONE, done.status)
            assertNotNull(done.result)
            assertEquals(1000L, done.result!!.steamAppId)
            assertEquals(branchV1.buildToken, done.result!!.buildToken)
            assertEquals(1, done.result!!.launchTargets.count { it.primary })
            assertEquals("bin/game.exe", done.result!!.launchTargets.first().exeRelPath)
            assertArrayEquals(exeBytes, File(gameDir, "bin/game.exe").readBytes())
            assertArrayEquals(dataBytes, File(gameDir, "assets/pack.dat").readBytes())
            assertEquals(0, source.activeDownloadCount.get())

            // Cross-UID isolation
            try {
                coordinator.attach(20200, installId, FileBroker(broker), RecordingCallback().callback)
                fail("Foreign UID should not attach")
            } catch (e: PluginException) {
                assertEquals(PluginError.CODE_NOT_FOUND, e.error.code)
            }

            // Terminal replay after simulated plugin process restart
            val restartedStore = SteamInstallStore(storeFile)
            val restartedCoordinator = AmphoraInstallCoordinator(
                downloader = SteamDepotDownloader(taskExec, chunkExec, source, restartedStore),
                store = restartedStore,
                gameLookup = { _, _ -> gameV1 },
                message = { "err:$it" },
                sinkFactory = ::localSinkAdapter,
            )
            val replayCb = RecordingCallback()
            restartedCoordinator.attach(10100, installId, FileBroker(broker), replayCb.callback)
            val replayed = replayCb.awaitTerminal()
            assertEquals(InstallState.STATUS_DONE, replayed.status)
            assertEquals(branchV1.buildToken, replayed.result!!.buildToken)
            assertEquals(SteamBinaryArch.X64, restartedStore.findBinaryArch(10100, 1000, "bin/game.exe"))
            assertNull(restartedStore.findBinaryArch(20200, 1000, "bin/game.exe"))
            assertEquals(setOf(401920, 570660), restartedStore.findOwnedDlcIds(10100, 1000))
            assertTrue(restartedStore.findOwnedDlcIds(20200, 1000).isEmpty())

            // Convergent re-install with same buildToken (verify=false) skips all downloads
            val chunksBeforeConverge = source.downloadedChunks.get()
            val convergeCb = RecordingCallback()
            val convergeId = coordinator.start(
                callerUid = 10100,
                game = gameV1,
                branch = branchV1,
                req = InstallRequest().apply {
                    sourceGameId = "1000"
                    variantId = "public"
                    installedToken = branchV1.buildToken
                    verify = false
                },
                sink = FileBroker(broker),
                cb = convergeCb.callback,
            )
            assertEquals(InstallState.STATUS_DONE, convergeCb.awaitTerminal().status)
            assertEquals(chunksBeforeConverge, source.downloadedChunks.get())

            // Delta update: depot 1002 unchanged, depot 1001 updated
            val exeBytesV2 = "MZ\u0000\u0000fake-windows-binary-v2-patched".repeat(150).toByteArray(Charsets.UTF_8)
            val depot1V2 = buildMockDepotPlan(1001, 1000, 11L, mapOf("bin/game.exe" to exeBytesV2), 1024)
            source.put(1001 to 11L, depot1V2)
            val branchV2 = branchV1.copy(
                buildId = "101",
                depots = listOf(
                    SteamDepotSpec(1001, 1000, 11L, exeBytesV2.size.toLong(), exeBytesV2.size.toLong()),
                    SteamDepotSpec(1002, 1000, 20L, dataBytes.size.toLong(), dataBytes.size.toLong()),
                ),
            )
            val gameV2 = mockGame(1000, "Test Steam Game", branchV2, "bin/game.exe", "bin")
            val resolvedBeforeDelta = source.resolvedDepots.get()
            val deltaCb = RecordingCallback()
            val deltaId = coordinator.start(
                callerUid = 10100,
                game = gameV2,
                branch = branchV2,
                req = InstallRequest().apply {
                    sourceGameId = "1000"
                    variantId = "public"
                    installedToken = branchV1.buildToken
                    verify = false
                },
                sink = FileBroker(broker),
                cb = deltaCb.callback,
            )
            assertEquals(InstallState.STATUS_DONE, deltaCb.awaitTerminal().status)
            assertArrayEquals(exeBytesV2, File(gameDir, "bin/game.exe").readBytes())
            assertArrayEquals(dataBytes, File(gameDir, "assets/pack.dat").readBytes())
            assertEquals(1, source.resolvedDepots.get() - resolvedBeforeDelta)

            for (id in listOf(installId, convergeId, deltaId)) {
                coordinator.control(10100, id, InstallAction.FORGET)
            }
            try {
                coordinator.attach(10100, installId, FileBroker(broker), RecordingCallback().callback)
                fail("Expected CODE_NOT_FOUND after FORGET")
            } catch (e: PluginException) {
                assertEquals(PluginError.CODE_NOT_FOUND, e.error.code)
            }
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun coordinatorPauseResumeCancelHostDisconnectAndStorageCheck() {
        val gameDir = tmp.newFolder("game-ctrl")
        val storeFile = File(tmp.newFolder("plugin-ctrl"), "installs.json")
        val payload = ByteArray(12 * 1024) { (it % 251).toByte() }
        val depot = buildMockDepotPlan(2001, 2000, 1L, mapOf("slow.exe" to payload), 1024)
        val source = FakeDepotSource(mapOf((2001 to 1L) to depot), perChunkDelayMs = 45L)
        val branch = SteamBranchSpec(
            name = "public",
            buildId = "1",
            isDefault = true,
            depots = listOf(SteamDepotSpec(2001, 2000, 1L, payload.size.toLong(), payload.size.toLong())),
        )
        val game = mockGame(2000, "Slow Game", branch, "slow.exe", null)

        val taskExec = Executors.newCachedThreadPool()
        val chunkExec = Executors.newSingleThreadExecutor()
        val store = SteamInstallStore(storeFile)
        val downloader = SteamDepotDownloader(taskExec, chunkExec, source, store, maxConcurrentChunks = 1)
        val coordinator = AmphoraInstallCoordinator(
            downloader = downloader,
            store = store,
            gameLookup = { _, _ -> game },
            message = { "err:$it" },
            sinkFactory = ::localSinkAdapter,
        )

        try {
            // 1. Storage pre-check failure
            val tightBroker = LocalBroker(gameDir, allocatableOverride = 512L)
            val storageCb = RecordingCallback()
            coordinator.start(
                callerUid = 500,
                game = game,
                branch = branch,
                req = InstallRequest().apply {
                    sourceGameId = "2000"
                    variantId = "public"
                },
                sink = FileBroker(tightBroker),
                cb = storageCb.callback,
            )
            val storageFail = storageCb.awaitTerminal()
            assertEquals(InstallState.STATUS_FAILED, storageFail.status)
            assertEquals(PluginError.CODE_STORAGE, storageFail.error?.code)

            // 2. Live PAUSE -> RESUME -> Host Disconnect -> Reattach -> DONE
            val broker1 = LocalBroker(gameDir)
            val cb1 = RecordingCallback()
            val id = coordinator.start(
                callerUid = 500,
                game = game,
                branch = branch,
                req = InstallRequest().apply {
                    sourceGameId = "2000"
                    variantId = "public"
                },
                sink = FileBroker(broker1),
                cb = cb1.callback,
            )
            assertTrue(cb1.awaitStatus(InstallState.STATUS_RUNNING))
            coordinator.control(500, id, InstallAction.PAUSE)
            assertTrue(cb1.awaitStatus(InstallState.STATUS_PAUSED))

            val beforeResume = cb1.states.size
            coordinator.control(500, id, InstallAction.RESUME)
            assertTrue(cb1.awaitStatus(InstallState.STATUS_RUNNING, minIndex = beforeResume))

            coordinator.onHostDisconnected(500, id)
            assertTrue(cb1.awaitStatus(InstallState.STATUS_WAITING_HOST))

            val broker2 = LocalBroker(gameDir)
            val cb2 = RecordingCallback()
            coordinator.attach(500, id, FileBroker(broker2), cb2.callback)
            val done = cb2.awaitTerminal()
            assertEquals(InstallState.STATUS_DONE, done.status)
            assertArrayEquals(payload, File(gameDir, "slow.exe").readBytes())

            // 3. CANCEL + immediate broker revocation -> STATUS_CANCELLED
            val gameDir3 = tmp.newFolder("game-cancel")
            val broker3 = LocalBroker(gameDir3)
            val cb3 = RecordingCallback()
            val cancelId = coordinator.start(
                callerUid = 500,
                game = game,
                branch = branch,
                req = InstallRequest().apply {
                    sourceGameId = "2000"
                    variantId = "public"
                },
                sink = FileBroker(broker3),
                cb = cb3.callback,
            )
            assertTrue(cb3.awaitStatus(InstallState.STATUS_RUNNING))
            broker3.revoke()
            coordinator.control(500, cancelId, InstallAction.CANCEL)
            val cancelled = cb3.awaitTerminal()
            assertEquals(InstallState.STATUS_CANCELLED, cancelled.status)
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun coordinatorForgetPreventsGhostResurrectionAndRegistersTaskBeforeAnchor() {
        val payload = ByteArray(8 * 1024) { (it * 13).toByte() }
        val bundle = buildMockDepotPlan(
            depotId = 7001,
            appId = 7000,
            manifestGid = 1L,
            files = mapOf("Game.exe" to payload),
            chunkSize = 2048,
        )
        val chunkEntered = CountDownLatch(1)
        val releaseChunk = CountDownLatch(1)
        val source = object : SteamDepotSource {
            override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String) = bundle.plan

            override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec) =
                downloadChunk(plan, chunk) { false }

            override fun downloadChunk(
                plan: DepotDownloadPlan,
                chunk: DepotChunkSpec,
                isCancelled: () -> Boolean,
            ): ByteArray {
                chunkEntered.countDown()
                releaseChunk.await(5, TimeUnit.SECONDS)
                if (isCancelled()) throw java.util.concurrent.CancellationException("forgotten")
                val hex = SteamChunkCodec.hex(chunk.chunkIdSha1)
                return bundle.chunksByHex.getValue(hex).copyOf()
            }
        }

        val store = SteamInstallStore(File(tmp.newFolder("forget-store"), "installs.json"))
        val taskExec = Executors.newSingleThreadExecutor()
        val chunkExec = Executors.newFixedThreadPool(2)
        val runningAtAnchorStart = AtomicBoolean(false)
        lateinit var coordinator: AmphoraInstallCoordinator
        val anchor = object : SteamTransferAnchor {
            override fun start(installId: String, title: String, estimatedBytes: Long, allowMetered: Boolean) {
                runningAtAnchorStart.set(coordinator.isRunning(installId))
            }

            override fun stop(installId: String) = Unit
        }

        val branch = SteamBranchSpec(
            name = "public",
            buildId = "1",
            isDefault = true,
            depots = listOf(SteamDepotSpec(7001, 7000, 1L, bundle.plan.totalUncompressedSize, 0L)),
        )
        val game = mockGame(7000, "ForgetTest", branch, "Game.exe", null)

        try {
            val downloader = SteamDepotDownloader(taskExec, chunkExec, source, store, maxConcurrentChunks = 2)
            coordinator = AmphoraInstallCoordinator(
                downloader = downloader,
                store = store,
                gameLookup = { _, _ -> game },
                message = { "err-$it" },
                sinkFactory = ::localSinkAdapter,
                anchor = anchor,
            )

            val broker = LocalBroker(tmp.newFolder("forget-game"))
            val cb = RecordingCallback()
            val req = InstallRequest().apply {
                sourceGameId = "7000"
                variantId = "public"
                locale = "en-US"
            }
            val installId = coordinator.start(500, game, branch, req, FileBroker(broker), cb.callback)
            assertTrue("tasks[key] must be registered before anchor.start()", runningAtAnchorStart.get())
            assertTrue(chunkEntered.await(5, TimeUnit.SECONDS))

            coordinator.control(500, installId, InstallAction.FORGET)
            releaseChunk.countDown()
            // Wait briefly for cancelled worker thread to unwind and invoke onCancelled().
            Thread.sleep(150)
            assertNull("FORGET must not be resurrected by late onCancelled()", store.get(500, installId))
            assertFalse("LiveTask must be removed after FORGET", coordinator.isRunning(installId))
        } finally {
            releaseChunk.countDown()
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    // --- Fixtures ---

    private data class MockDepotBundle(val plan: DepotDownloadPlan, val chunksByHex: Map<String, ByteArray>)

    private fun buildMockDepotPlan(
        depotId: Int,
        appId: Int,
        manifestGid: Long,
        files: Map<String, ByteArray>,
        chunkSize: Int,
    ): MockDepotBundle {
        val depotKey = ByteArray(32) { (it + depotId).toByte() }
        val chunkMap = LinkedHashMap<String, ByteArray>()
        val filePlans = ArrayList<DepotFilePlan>()
        var total = 0L
        for ((path, content) in files) {
            total += content.size
            val chunks = ArrayList<DepotChunkSpec>()
            var offset = 0
            while (offset < content.size) {
                val len = minOf(chunkSize, content.size - offset)
                val slice = content.copyOfRange(offset, offset + len)
                val sha = SteamChunkCodec.sha1(slice)
                chunkMap[SteamChunkCodec.hex(sha)] = slice
                chunks += DepotChunkSpec(sha, 0, offset.toLong(), len, len)
                offset += len
            }
            filePlans += DepotFilePlan(
                relPath = path,
                isDirectory = false,
                isSymlink = false,
                totalSize = content.size.toLong(),
                sha1Hash = SteamChunkCodec.sha1(content),
                chunks = chunks,
            )
        }
        return MockDepotBundle(
            plan = DepotDownloadPlan(depotId, appId, manifestGid, depotKey, total, filePlans),
            chunksByHex = chunkMap,
        )
    }

    private fun mockGame(
        appId: Int,
        title: String,
        branch: SteamBranchSpec,
        exeRelPath: String,
        workingDirRel: String?,
    ): SteamGameRecord = SteamGameRecord(
        appId = appId,
        title = title,
        developer = "Test Dev",
        publisher = "Test Pub",
        summary = "Test summary",
        changeNumber = 1,
        owned = true,
        isFreeToPlay = false,
        priceDisplay = null,
        hasWindowsSupport = true,
        unsupportedAntiCheat = null,
        branches = listOf(branch),
        launchEntries = listOf(
            SteamLaunchEntry(exeRelPath, workingDirRel, emptyList(), title, "default", "64"),
        ),
        artwork = SteamArtworkUrls(emptyList(), emptyList(), emptyList()),
    )

    private class FakeDepotSource(
        initial: Map<Pair<Int, Long>, MockDepotBundle>,
        private val perChunkDelayMs: Long = 0L,
    ) : SteamDepotSource {
        private val bundles = LinkedHashMap(initial)
        val resolvedDepots = AtomicInteger(0)
        val downloadedChunks = AtomicInteger(0)
        val activeDownloadCount = AtomicInteger(0)

        fun put(key: Pair<Int, Long>, bundle: MockDepotBundle) {
            bundles[key] = bundle
        }

        override fun beginDownload() {
            activeDownloadCount.incrementAndGet()
        }

        override fun endDownload() {
            activeDownloadCount.decrementAndGet()
        }

        override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String): DepotDownloadPlan {
            resolvedDepots.incrementAndGet()
            return bundles[depot.depotId to depot.manifestGid]?.plan
                ?: throw IOException("Unknown depot ${depot.depotId}:${depot.manifestGid}")
        }

        override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec): ByteArray {
            if (perChunkDelayMs > 0L) Thread.sleep(perChunkDelayMs)
            downloadedChunks.incrementAndGet()
            val bundle = bundles[plan.depotId to plan.manifestGid] ?: throw IOException("Missing bundle")
            val hex = SteamChunkCodec.hex(chunk.chunkIdSha1)
            return bundle.chunksByHex[hex]?.copyOf() ?: throw IOException("Missing chunk $hex")
        }
    }

    private class LocalBroker(val root: File, val allocatableOverride: Long = 10L * 1024 * 1024 * 1024) :
        IFileBroker.Stub() {
        private val revoked = AtomicBoolean(false)
        private val dead = AtomicBoolean(false)

        fun revoke() = revoked.set(true)

        fun checkAlive() {
            if (revoked.get()) throw SecurityException("FileBroker revoked")
            if (dead.get()) throw DeadObjectException("Host died")
        }

        override fun open(relPath: String, mode: Int): ParcelFileDescriptor {
            checkAlive()
            throw UnsupportedOperationException()
        }

        override fun rename(fromRel: String, toRel: String): Boolean {
            checkAlive()
            throw UnsupportedOperationException()
        }

        override fun delete(relPath: String, recursive: Boolean): Boolean {
            checkAlive()
            throw UnsupportedOperationException()
        }

        override fun stat(relPath: String): FileStat? {
            checkAlive()
            throw UnsupportedOperationException()
        }

        override fun list(relPath: String, pageToken: String?, pageSize: Int): FileListPage {
            checkAlive()
            throw UnsupportedOperationException()
        }

        override fun allocatableBytes(): Long {
            checkAlive()
            return allocatableOverride
        }
    }

    private fun localSinkAdapter(broker: FileBroker): DepotFileSink {
        val local = broker.remote as LocalBroker
        val delegate = LocalDirectoryFileSink(local.root, local.allocatableOverride)
        return object : DepotFileSink {
            private fun <T> guarded(block: () -> T): T = try {
                local.checkAlive()
                block()
            } catch (e: DeadObjectException) {
                throw SinkDisconnectedException(e)
            }

            override fun stat(relPath: String) = guarded { delegate.stat(relPath) }
            override fun openWriteSession(relPath: String) = guarded { delegate.openWriteSession(relPath) }
            override fun openReadSession(relPath: String) = guarded { delegate.openReadSession(relPath) }
            override fun createEmptyFile(relPath: String) = guarded { delegate.createEmptyFile(relPath) }
            override fun mkdirs(relPath: String) = guarded { delegate.mkdirs(relPath) }
            override fun rename(fromRel: String, toRel: String) = guarded { delegate.rename(fromRel, toRel) }
            override fun delete(relPath: String, recursive: Boolean) = guarded { delegate.delete(relPath, recursive) }
            override fun listTree(excludePrefixes: Set<String>) = guarded { delegate.listTree(excludePrefixes) }
            override fun computeSha1(relPath: String) = guarded { delegate.computeSha1(relPath) }
            override fun allocatableBytes() = guarded { delegate.allocatableBytes() }
        }
    }

    private class RecordingCallback {
        val states = CopyOnWriteArrayList<InstallState>()
        val progress = CopyOnWriteArrayList<InstallProgress>()
        private val terminalLatch = CountDownLatch(1)

        private val stub = object : IInstallCallback.Stub() {
            override fun onProgress(p: InstallProgress) {
                progress += p
            }

            override fun onState(s: InstallState) {
                states += s
                if (s.status == InstallState.STATUS_DONE ||
                    s.status == InstallState.STATUS_FAILED ||
                    s.status == InstallState.STATUS_CANCELLED
                ) {
                    terminalLatch.countDown()
                }
            }
        }

        val callback = InstallCallback(stub)

        fun awaitTerminal(timeoutSec: Long = 15): InstallState {
            assertTrue(
                "Timed out waiting for terminal state; got ${states.map { it.status }}",
                terminalLatch.await(timeoutSec, TimeUnit.SECONDS),
            )
            return states.last {
                it.status == InstallState.STATUS_DONE ||
                    it.status == InstallState.STATUS_FAILED ||
                    it.status == InstallState.STATUS_CANCELLED
            }
        }

        fun awaitStatus(target: Int, minIndex: Int = 0, timeoutMs: Long = 10_000L): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (states.drop(minIndex).any { it.status == target }) return true
                Thread.sleep(15)
            }
            return false
        }
    }
}
