package io.github.depotcore.steam

import com.github.luben.zstd.Zstd
import com.sun.net.httpserver.HttpServer
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.types.DepotManifest
import `in`.dragonbra.javasteam.types.KeyValue
import `in`.dragonbra.javasteam.util.Adler32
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
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

class SteamSdkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun appInfoParserHandlesDepotsDlcDepotFromAppLaunchAndArtwork() {
        val mainVdf = """
            "appinfo"
            {
                "common"
                {
                    "name" "Hollow Knight"
                    "type" "Game"
                    "oslist" "windows,macos,linux"
                    "developer" "Team Cherry"
                    "icon" "iconhash123"
                    "library_assets_full"
                    {
                        "library_header"
                        {
                            "image2x"
                            {
                                "schinese" "abc123/header_schinese_2x.jpg"
                                "english" "def456/header_2x.jpg"
                            }
                        }
                        "library_hero"
                        {
                            "image"
                            {
                                "english" "hero789/library_hero.jpg"
                            }
                        }
                    }
                }
                "extended"
                {
                    "listofdlc" "367521,367522"
                }
                "config"
                {
                    "launch"
                    {
                        "0"
                        {
                            "executable" "bin\\hollow_knight.exe"
                            "workingdir" "bin"
                            "arguments" "-windowed \"--lang=zh\""
                            "type" "default"
                            "config"
                            {
                                "oslist" "windows"
                                "osarch" "64"
                            }
                        }
                        "1"
                        {
                            "executable" "hollow_knight_32.exe"
                            "type" "default"
                            "config"
                            {
                                "oslist" "windows"
                                "osarch" "32"
                            }
                        }
                        "2"
                        {
                            "executable" "hollow_knight.x86_64"
                            "config"
                            {
                                "oslist" "linux"
                            }
                        }
                    }
                }
                "depots"
                {
                    "228988"
                    {
                        "sharedinstall" "1"
                        "depotfromapp" "228980"
                    }
                    "367521"
                    {
                        "dlcappid" "367521"
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "1111" "size" "500" } }
                    }
                    "367522"
                    {
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "2222" "size" "600" } }
                    }
                    "367523"
                    {
                        "config" { "oslist" "windows" }
                        "manifests"
                        {
                            "public" { "gid" "9001" "size" "4000" "download" "2000" }
                            "beta" { "gid" "9002" "size" "4100" "download" "2050" }
                        }
                    }
                    "367524"
                    {
                        "config" { "oslist" "macos" }
                        "manifests" { "public" { "gid" "8888" "size" "4000" } }
                    }
                    "367525"
                    {
                        "depotfromapp" "999999"
                    }
                    "branches"
                    {
                        "public" { "buildid" "12345" }
                        "beta" { "buildid" "12346" "description" "Public Beta" }
                        "secret" { "buildid" "12347" "pwdrequired" "1" }
                    }
                }
            }
        """.trimIndent()

        val parentVdf = """
            "appinfo"
            {
                "depots"
                {
                    "367525"
                    {
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "5555" "size" "1000" } }
                    }
                }
            }
        """.trimIndent()

        val mainKv = KeyValue.loadFromString(mainVdf)!!
        val parentKv = KeyValue.loadFromString(parentVdf)!!

        val parsed = SteamAppInfoParser.parseAppInfo(
            appId = 367520,
            changeNumber = 42,
            root = mainKv,
            ownedAppIds = setOf(367520, 367521),
            ownedDepotIds = setOf(367523, 367525),
            preferredLanguage = "schinese",
            externalDepotsByApp = mapOf(999999 to parentKv["depots"]),
        )!!

        assertEquals("Hollow Knight", parsed.title)
        assertEquals("Team Cherry", parsed.developer)
        assertTrue(parsed.owned)
        assertTrue(parsed.hasWindowsSupport)
        assertNull(parsed.unsupportedAntiCheat)

        assertEquals(listOf("public", "beta"), parsed.branches.map { it.name })
        val pub = parsed.defaultBranch!!
        assertEquals("public", pub.name)
        assertTrue(pub.isDefault)
        assertEquals(setOf(367521, 367523, 367525), pub.depots.map { it.depotId }.toSet())
        assertEquals(5500L, pub.sizeBytes)
        assertEquals(999999, pub.depots.first { it.depotId == 367525 }.sourceAppId)

        val parsedManifests = SteamAppInfoParser.parseInstalledManifests(pub.buildToken)
        assertEquals(mapOf(367521 to 1111L, 367523 to 9001L, 367525 to 5555L), parsedManifests)

        assertEquals(2, parsed.launchEntries.size)
        assertEquals("bin/hollow_knight.exe", parsed.launchEntries[0].exeRelPath)
        assertEquals("bin", parsed.launchEntries[0].workingDirRel)
        assertEquals(listOf("-windowed", "--lang=zh"), parsed.launchEntries[0].args)
        assertEquals("hollow_knight_32.exe", parsed.launchEntries[1].exeRelPath)

        assertTrue(parsed.artwork.coverCandidates.first().endsWith("/367520/abc123/header_schinese_2x.jpg"))
        assertTrue(parsed.artwork.heroCandidates.first().endsWith("/367520/hero789/library_hero.jpg"))
        assertTrue(parsed.artwork.iconCandidates.first().endsWith("/367520/iconhash123.jpg"))
    }

    @Test
    fun appInfoParserFiltersMutuallyExclusiveOsArchAndStrictlyChecksDlc() {
        val dualArchVdf = """
            "appinfo"
            {
                "common" { "name" "Dual Arch Game" "type" "Game" "oslist" "windows" }
                "depots"
                {
                    "101" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "1" "size" "1000" } } }
                    "102" { "config" { "oslist" "windows" "osarch" "32" } "manifests" { "public" { "gid" "2" "size" "500" } } }
                    "103" { "config" { "oslist" "windows" "osarch" "64" } "manifests" { "public" { "gid" "3" "size" "700" } } }
                    "104" { "dlcappid" "999" "config" { "oslist" "windows" } "manifests" { "public" { "gid" "4" "size" "900" } } }
                    "branches" { "public" { "buildid" "10" } }
                }
            }
        """.trimIndent()
        val dualParsed = SteamAppInfoParser.parseAppInfo(
            appId = 100,
            changeNumber = 1,
            root = KeyValue.loadFromString(dualArchVdf)!!,
            ownedAppIds = emptySet(),
            ownedDepotIds = emptySet(),
        )!!
        // Keeps arch-neutral 101 + 64-bit 103; drops conflicting 32-bit 102 and unowned DLC 104 even with empty owned set.
        assertEquals(setOf(101, 103), dualParsed.defaultBranch!!.depots.map { it.depotId }.toSet())
        assertEquals(1700L, dualParsed.defaultBranch!!.sizeBytes)

        // 32-bit-only legacy title keeps its 32-bit depot.
        val legacy32Vdf = """
            "appinfo"
            {
                "common" { "name" "Legacy 32" "type" "Game" "oslist" "windows" }
                "depots"
                {
                    "201" { "config" { "oslist" "windows" "osarch" "32" } "manifests" { "public" { "gid" "1" "size" "800" } } }
                    "branches" { "public" { "buildid" "1" } }
                }
            }
        """.trimIndent()
        val legacyParsed = SteamAppInfoParser.parseAppInfo(
            appId = 200,
            changeNumber = 1,
            root = KeyValue.loadFromString(legacy32Vdf)!!,
            ownedAppIds = setOf(200),
            ownedDepotIds = emptySet(),
        )!!
        assertEquals(listOf(201), legacyParsed.defaultBranch!!.depots.map { it.depotId })
    }

    @Test
    fun picsCachePersistsAndReloadsVdfAcrossRestarts() {
        val dir = tmp.newFolder("pics-cache")
        val kv = KeyValue.loadFromString(
            """
            "appinfo" { "common" { "name" "Portal 2" "type" "Game" } }
            """.trimIndent(),
        )!!
        val writer = SteamPicsCache(dir)
        writer.putAll(mapOf(620 to (999123 to kv)))

        val reader = SteamPicsCache(dir)
        val loaded = reader.get(620)
        assertNotNull(loaded)
        assertEquals(999123, loaded!!.first)
        assertEquals("Portal 2", loaded.second["common"]["name"].asString())
        assertEquals(mapOf(620 to 999123), reader.cachedChangeNumbers())
    }

    @Test
    fun chunkCodecRoundTripsAesVZipAndVZstdAndRejectsCorruption() {
        SteamCryptoInit.ensureInitialized()
        val depotKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val iv = ByteArray(16) { (it + 11).toByte() }
        val payload = "Steam Depot SDK Chunk Payload! ".repeat(64).toByteArray(Charsets.UTF_8)
        val sha1 = SteamChunkCodec.sha1(payload)
        val adler = Adler32.calculate(payload)

        val rawEnc = SteamChunkCodec.encryptAes256EcbCbc(payload, depotKey, iv)
        assertArrayEquals(payload, SteamChunkCodec.decryptAes256EcbCbc(rawEnc, depotKey))

        val vzipBytes = buildVzipFrame(payload)
        val vzipEncrypted = SteamChunkCodec.encryptAes256EcbCbc(vzipBytes, depotKey, iv)
        val vzipChunk = ChunkData(sha1, adler, 0L, vzipEncrypted.size, payload.size)
        assertArrayEquals(payload, SteamChunkCodec.decodeAndVerify(vzipChunk, vzipEncrypted, depotKey))

        val vzstdBytes = buildVzstdFrame(payload)
        val vzstdEncrypted = SteamChunkCodec.encryptAes256EcbCbc(vzstdBytes, depotKey, iv)
        val vzstdChunk = ChunkData(sha1, adler, 0L, vzstdEncrypted.size, payload.size)
        assertArrayEquals(payload, SteamChunkCodec.decodeAndVerify(vzstdChunk, vzstdEncrypted, depotKey))

        val badShaChunk = ChunkData(ByteArray(20) { 0x55 }, adler, 0L, vzstdEncrypted.size, payload.size)
        try {
            SteamChunkCodec.decodeAndVerify(badShaChunk, vzstdEncrypted, depotKey)
            fail("Expected IOException on SHA-1 mismatch")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun jwtExtractionAndCredentialsJsonRoundTrip() {
        val payloadJson = """{"sub":"76561198012345678","jti":"9876543210"}"""
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.toByteArray(Charsets.UTF_8))
        val fakeJwt = "eyJhbGciOiJFZERTQSJ9.$b64.c2ln"
        assertEquals(76561198012345678L, SteamSessionManager.extractJwtSteamId(fakeJwt))
        assertEquals(9876543210L, SteamSessionManager.extractJwtTokenId(fakeJwt))

        val creds = SteamCredentials("gordon", 76561198012345678L, fakeJwt, "guard1", 42, "Gordon Freeman")
        val roundTripped = AndroidKeystoreCredentialVault.parseJson(AndroidKeystoreCredentialVault.toJson(creds))
        assertEquals(creds, roundTripped)
        assertEquals("Gordon Freeman", roundTripped?.displayName)
    }

    @Test
    fun storeHttpClientParsesSearchFeaturedAndStreamsArtwork() {
        val searchHits = SteamStoreHttpClient.parseStoreSearchJson(
            """
            {"items":[
              {"id":620,"name":"Portal 2","platforms":{"windows":true},"price":{"currency":"USD","final":999},"tiny_image":"https://cdn/620.jpg"},
              {"id":440,"name":"Team Fortress 2","platforms":{"windows":true}}
            ]}
            """.trimIndent(),
        )
        assertEquals(2, searchHits.size)
        assertEquals("USD 9.99", searchHits[0].priceDisplay)
        assertFalse(searchHits[0].isFree)
        assertTrue(searchHits[1].isFree)

        val featured = SteamStoreHttpClient.parseFeaturedCategoriesJson(
            """
            {"top_sellers":{"items":[
              {"id":1091500,"name":"Cyberpunk 2077","windows_available":true,"final_price":5999,"currency":"USD","header_image":"https://cdn/cp.jpg"}
            ]}}
            """.trimIndent(),
            "top_sellers",
        )
        assertEquals(1, featured.size)
        assertEquals(1091500, featured[0].appId)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        server.createContext("/cover.png") { ex ->
            ex.sendResponseHeaders(200, fakePng.size.toLong())
            ex.responseBody.use { it.write(fakePng) }
        }
        server.start()
        try {
            val client = SteamStoreHttpClient("http://127.0.0.1:${server.address.port}")
            val out = ByteArrayOutputStream()
            val ok = client.streamArtwork(
                listOf(
                    "http://127.0.0.1:${server.address.port}/missing.png",
                    "http://127.0.0.1:${server.address.port}/cover.png",
                ),
                out,
            )
            assertTrue(ok)
            assertArrayEquals(fakePng, out.toByteArray())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun downloaderHandlesCaseInsensitiveMergeEmptyDirsDlcSkipDeltaAndVerify() {
        val gameDir = tmp.newFolder("game-root")
        val checkpointsDir = tmp.newFolder("checkpoints")
        val exeBytes = "MZ\u0000\u0000fake-windows-binary-v1".repeat(200).toByteArray(Charsets.UTF_8)
        val basePak = "BASE_PAK_V1_".repeat(200).toByteArray(Charsets.UTF_8)
        val patchPak = "PATCHED_PAK_OVERRIDE_".repeat(220).toByteArray(Charsets.UTF_8)
        val langDat = "LANG_DATA_".repeat(150).toByteArray(Charsets.UTF_8)

        // Depot 1 creates Data/pack.dat + empty Logs directory.
        // Depot 2 overwrites with different casing data/PACK.DAT and adds data/lang.dat (should share Data/).
        // Depot 3 is an unentitled DLC depot that throws ACCESS_DENIED and should be gracefully skipped!
        val depot1 = buildMockDepotPlan(
            depotId = 1001,
            appId = 1000,
            manifestGid = 10L,
            files = mapOf("bin/game.exe" to exeBytes, "Data/pack.dat" to basePak),
            emptyDirs = listOf("Logs/crash"),
            chunkSize = 1024,
        )
        val depot2 = buildMockDepotPlan(
            depotId = 1002,
            appId = 1000,
            manifestGid = 20L,
            files = mapOf("data/PACK.DAT" to patchPak, "data/lang.dat" to langDat),
            chunkSize = 1024,
        )

        val source = FakeDepotSource(
            initial = mapOf((1001 to 10L) to depot1, (1002 to 20L) to depot2),
            deniedDepots = setOf(1003),
        )
        val branch = SteamBranchSpec(
            name = "public",
            buildId = "100",
            isDefault = true,
            depots = listOf(
                SteamDepotSpec(1001, 1000, 10L, (exeBytes.size + basePak.size).toLong(), 0L),
                SteamDepotSpec(1002, 1000, 20L, (patchPak.size + langDat.size).toLong(), 0L),
                SteamDepotSpec(1003, 1000, 30L, 500L, 0L, dlcAppId = 1099),
            ),
        )
        val game = mockGame(1000, "Case Merge Game", branch, "bin/game.exe", "bin")

        val taskExec = Executors.newCachedThreadPool()
        val chunkExec = Executors.newFixedThreadPool(4)
        val downloader = SteamDepotDownloader(
            taskExecutor = taskExec,
            chunkExecutor = chunkExec,
            depotSource = source,
            checkpointStore = FileChunkCheckpointStore(checkpointsDir),
            maxConcurrentChunks = 4,
        )

        try {
            val sink = LocalDirectoryFileSink(gameDir)
            val listener = RecordingListener()
            downloader.start("t-1", game, branch, sink, listener)

            val result = listener.awaitResult()
            assertEquals(1000, result.appId)
            assertEquals("bin/game.exe", result.launchTargets.first().exeRelPath)
            assertArrayEquals(exeBytes, File(gameDir, "bin/game.exe").readBytes())
            // Case-insensitive merge: Data/pack.dat holds depot 2's override, and Data/lang.dat shares Data/.
            assertArrayEquals(patchPak, File(gameDir, "Data/pack.dat").readBytes())
            assertArrayEquals(langDat, File(gameDir, "Data/lang.dat").readBytes())
            assertTrue("Empty manifest dir should be materialized", File(gameDir, "Logs/crash").isDirectory)
            assertEquals(0, source.activeDownloadCount.get())

            // Verify/repair restores deleted exe without re-downloading intact Data/pack.dat
            assertTrue(File(gameDir, "bin/game.exe").delete())
            val chunksBeforeVerify = source.downloadedChunks.get()
            val verifyListener = RecordingListener()
            downloader.start(
                "t-verify",
                game,
                branch,
                sink,
                verifyListener,
                installedToken = branch.buildToken,
                verify = true,
            )
            verifyListener.awaitResult()
            assertArrayEquals(exeBytes, File(gameDir, "bin/game.exe").readBytes())
            val exeChunkCount = depot1.plan.files.first { it.relPath == "bin/game.exe" }.chunks.size
            assertEquals(exeChunkCount, source.downloadedChunks.get() - chunksBeforeVerify)
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    // --- Helpers ---

    private fun buildVzipFrame(plain: ByteArray): ByteArray {
        val options = LZMA2Options(LZMA2Options.PRESET_DEFAULT)
        val lzmaStream = ByteArrayOutputStream()
        LZMAOutputStream(lzmaStream, options, plain.size.toLong()).use { out ->
            out.write(plain)
        }
        val rawLzma = lzmaStream.toByteArray()
        val props = rawLzma.copyOfRange(0, 5)
        val body = rawLzma.copyOfRange(13, rawLzma.size)
        val crc = CRC32().apply { update(plain) }.value.toInt()
        val buf = ByteBuffer.allocate(7 + props.size + body.size + 10).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(byteArrayOf('V'.code.toByte(), 'Z'.code.toByte(), 'a'.code.toByte()))
        buf.putInt(0)
        buf.put(props)
        buf.put(body)
        buf.putInt(crc)
        buf.putInt(plain.size)
        buf.put(byteArrayOf('z'.code.toByte(), 'v'.code.toByte()))
        return buf.array()
    }

    private fun buildVzstdFrame(plain: ByteArray): ByteArray {
        val compressed = Zstd.compress(plain)
        val crc = CRC32().apply { update(plain) }.value.toInt()
        val buf = ByteBuffer.allocate(8 + compressed.size + 15).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(byteArrayOf('V'.code.toByte(), 'S'.code.toByte(), 'Z'.code.toByte(), 'a'.code.toByte()))
        buf.putInt(crc)
        buf.put(compressed)
        buf.putInt(crc)
        buf.putInt(plain.size)
        buf.putInt(0)
        buf.put(byteArrayOf('z'.code.toByte(), 's'.code.toByte(), 'v'.code.toByte()))
        return buf.array()
    }

    private data class MockDepotBundle(val plan: DepotDownloadPlan, val chunksByHex: Map<String, ByteArray>)

    private fun buildMockDepotPlan(
        depotId: Int,
        appId: Int,
        manifestGid: Long,
        files: Map<String, ByteArray>,
        emptyDirs: List<String> = emptyList(),
        chunkSize: Int,
    ): MockDepotBundle {
        val depotKey = ByteArray(32) { (it + depotId).toByte() }
        val chunkMap = LinkedHashMap<String, ByteArray>()
        val filePlans = ArrayList<DepotFilePlan>()
        var total = 0L

        for (dir in emptyDirs) {
            filePlans += DepotFilePlan(
                relPath = dir,
                isDirectory = true,
                isSymlink = false,
                totalSize = 0L,
                sha1Hash = ByteArray(0),
                chunks = emptyList(),
            )
        }
        for ((path, content) in files) {
            total += content.size
            val chunks = ArrayList<DepotChunkSpec>()
            var offset = 0
            while (offset < content.size) {
                val len = minOf(chunkSize, content.size - offset)
                val slice = content.copyOfRange(offset, offset + len)
                val sha = SteamChunkCodec.sha1(slice)
                val adler = Adler32.calculate(slice)
                chunkMap[SteamChunkCodec.hex(sha)] = slice
                chunks += DepotChunkSpec(sha, adler, offset.toLong(), len, len)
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
        private val deniedDepots: Set<Int> = emptySet(),
    ) : SteamDepotSource {
        private val bundles = LinkedHashMap(initial)
        val downloadedChunks = AtomicInteger(0)
        val activeDownloadCount = AtomicInteger(0)

        override fun beginDownload() {
            activeDownloadCount.incrementAndGet()
        }

        override fun endDownload() {
            activeDownloadCount.decrementAndGet()
        }

        override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String): DepotDownloadPlan {
            if (depot.depotId in deniedDepots) {
                throw SteamException(SteamErrorCode.ACCESS_DENIED, "Denied depot ${depot.depotId}")
            }
            return bundles[depot.depotId to depot.manifestGid]?.plan
                ?: throw IOException("Unknown depot ${depot.depotId}:${depot.manifestGid}")
        }

        override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec): ByteArray {
            downloadedChunks.incrementAndGet()
            val bundle = bundles[plan.depotId to plan.manifestGid] ?: throw IOException("Missing bundle")
            val hex = SteamChunkCodec.hex(chunk.chunkIdSha1)
            return bundle.chunksByHex[hex]?.copyOf() ?: throw IOException("Missing chunk $hex")
        }
    }

    @Test
    fun manifestCacheRoundTripsAndRejectsMismatchedEntry() {
        SteamCryptoInit.ensureInitialized()
        val dir = tmp.newFolder("manifest-cache")
        val cache = SteamManifestCache(dir)
        val manifest = DepotManifest().apply {
            depotID = 588431
            manifestGID = 3728416975799074482L
            totalUncompressedSize = 772437031L
            files = ArrayList()
        }

        assertTrue(cache.save(588431, 3728416975799074482L, manifest))
        val loaded = cache.load(588431, 3728416975799074482L)
        assertNotNull(loaded)
        assertEquals(588431, loaded!!.depotID)
        assertEquals(3728416975799074482L, loaded.manifestGID)
        assertEquals(772437031L, loaded.totalUncompressedSize)
        assertEquals(1, cache.size())

        // A file whose embedded gid disagrees with its cache key must be discarded.
        val wrongKey = File(dir, "588431_99.manifest")
        File(dir, "588431_3728416975799074482.manifest").copyTo(wrongKey, overwrite = true)
        assertNull(cache.load(588431, 99L))
        assertFalse(wrongKey.exists())
    }

    private class RecordingListener : DepotDownloadListener {
        val statuses = CopyOnWriteArrayList<DepotDownloadStatus>()
        private val latch = CountDownLatch(1)

        @Volatile private var result: DepotDownloadResult? = null

        @Volatile private var error: SteamException? = null

        override fun onStatus(status: DepotDownloadStatus) {
            statuses += status
        }

        override fun onComplete(result: DepotDownloadResult) {
            this.result = result
            latch.countDown()
        }

        override fun onFailed(error: SteamException) {
            this.error = error
            latch.countDown()
        }

        override fun onCancelled() {
            latch.countDown()
        }

        fun awaitResult(): DepotDownloadResult {
            assertTrue("Timed out waiting for download completion", latch.await(15, TimeUnit.SECONDS))
            error?.let { throw AssertionError("Unexpected failure: ${it.code}: ${it.message}", it) }
            return result ?: throw AssertionError("Download did not complete with result")
        }
    }
}
