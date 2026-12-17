package io.github.depotcore.core

import com.github.luben.zstd.Zstd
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DepotCoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun chunkCodecRoundTripsAesVZipVZstdAndZipAndRejectsCorruption() {
        val depotKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val iv = ByteArray(16) { (it + 11).toByte() }
        val payload = "DepotCore Pure Kotlin Chunk Payload! ".repeat(64).toByteArray(Charsets.UTF_8)
        val sha1 = SteamChunkCodec.sha1(payload)
        val adler = SteamChunkCodec.adler32(payload)

        val rawEnc = SteamChunkCodec.encryptAes256EcbCbc(payload, depotKey, iv)
        assertArrayEquals(payload, SteamChunkCodec.decryptAes256EcbCbc(rawEnc, depotKey))

        val vzipBytes = buildVzipFrame(payload)
        val vzipEncrypted = SteamChunkCodec.encryptAes256EcbCbc(vzipBytes, depotKey, iv)
        val vzipChunk = DepotChunkSpec(sha1, adler, 0L, vzipEncrypted.size, payload.size)
        assertArrayEquals(payload, SteamChunkCodec.decodeAndVerify(vzipChunk, vzipEncrypted, depotKey))

        val vzstdBytes = buildVzstdFrame(payload)
        val vzstdEncrypted = SteamChunkCodec.encryptAes256EcbCbc(vzstdBytes, depotKey, iv)
        val vzstdChunk = DepotChunkSpec(sha1, adler, 0L, vzstdEncrypted.size, payload.size)
        assertArrayEquals(payload, SteamChunkCodec.decodeAndVerify(vzstdChunk, vzstdEncrypted, depotKey))

        val zipBytes = buildZipFrame(payload)
        val zipEncrypted = SteamChunkCodec.encryptAes256EcbCbc(zipBytes, depotKey, iv)
        val zipChunk = DepotChunkSpec(sha1, adler, 0L, zipEncrypted.size, payload.size)
        assertArrayEquals(payload, SteamChunkCodec.decodeAndVerify(zipChunk, zipEncrypted, depotKey))

        val badShaChunk = DepotChunkSpec(ByteArray(20) { 0x55 }, adler, 0L, vzstdEncrypted.size, payload.size)
        try {
            SteamChunkCodec.decodeAndVerify(badShaChunk, vzstdEncrypted, depotKey)
            fail("Expected IOException on SHA-1 mismatch")
        } catch (_: IOException) {
            // expected
        }

        val badAdlerChunk = DepotChunkSpec(sha1, adler xor 0xFF, 0L, vzstdEncrypted.size, payload.size)
        try {
            SteamChunkCodec.decodeAndVerify(badAdlerChunk, vzstdEncrypted, depotKey)
            fail("Expected IOException on Adler32 mismatch")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun chunkCodecRejectsOversizedFramesAndZipBombs() {
        val payload = ByteArray(1024) { 0x42 }
        val zipBytes = buildZipFrame(payload)
        try {
            SteamChunkCodec.decompressPayload(zipBytes, expectedLength = 128)
            fail("Expected IOException when ZIP payload exceeds expectedLength")
        } catch (_: IOException) {
            // expected
        }

        val fakeVzstd = ByteArray(8 + 1 + 15).apply {
            this[0] = 'V'.code.toByte()
            this[1] = 'S'.code.toByte()
            this[2] = 'Z'.code.toByte()
            this[3] = 'a'.code.toByte()
            this[size - 3] = 'z'.code.toByte()
            this[size - 2] = 's'.code.toByte()
            this[size - 1] = 'v'.code.toByte()
            java.nio.ByteBuffer.wrap(this).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(size - 15 + 4, SteamChunkCodec.MAX_UNCOMPRESSED_CHUNK_BYTES + 1)
        }
        try {
            SteamChunkCodec.decompressPayload(fakeVzstd, expectedLength = 0)
            fail("Expected IOException for oversized VZstd header")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun localDirectoryFileSinkRejectsTraversalAndChunkKeysIncludeOffset() {
        val sink = LocalDirectoryFileSink(tmp.newFolder("sink-guard"))
        for (bad in listOf("../escape.txt", "a/../../escape.txt", "/abs.txt", "a\\b.txt", "a\u0000b")) {
            try {
                sink.stat(bad)
                fail("Expected SecurityException for $bad")
            } catch (_: SecurityException) {
                // expected
            }
        }
        val sha = ByteArray(20) { 0x11 }
        val c1 = DepotChunkSpec(sha, 0, offset = 0L, compressedLength = 4, uncompressedLength = 4)
        val c2 = DepotChunkSpec(sha, 0, offset = 4096L, compressedLength = 4, uncompressedLength = 4)
        assertTrue(SteamDepotDownloader.chunkDoneKey(c1) != SteamDepotDownloader.chunkDoneKey(c2))
    }

    @Test
    fun manifestCacheStoresLoadsRemovesAndTrimsRawBytes() {
        val dir = tmp.newFolder("manifest-cache")
        val cache = SteamManifestCache(dir, maxEntries = 2)
        val raw1 = byteArrayOf(0x1F, 0x2E, 0x3D, 0x4C)
        val raw2 = byteArrayOf(0x5A, 0x6B, 0x7C, 0x8D.toByte())
        val raw3 = byteArrayOf(0x11, 0x22, 0x33)

        assertFalse(cache.save(100, 1L, ByteArray(0)))
        assertTrue(cache.save(588431, 3728416975799074482L, raw1))
        val loaded = cache.load(588431, 3728416975799074482L)
        assertNotNull(loaded)
        assertEquals(588431, loaded!!.depotId)
        assertEquals(3728416975799074482L, loaded.manifestGid)
        assertArrayEquals(raw1, loaded.bytes)

        assertTrue(cache.save(588432, 2L, raw2))
        assertTrue(cache.save(588433, 3L, raw3))
        assertEquals(2, cache.size())

        cache.remove(588433, 3L)
        assertNull(cache.load(588433, 3L))
    }

    @Test
    fun unsignedManifestGidsFormatParseAndCacheWithoutNegativeStrings() {
        val highBitGid = 14_000_000_000_000_000_000UL.toLong()
        assertTrue(highBitGid < 0L)

        val dir = tmp.newFolder("manifest-cache-unsigned")
        val cache = SteamManifestCache(dir)
        val raw = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        assertTrue(cache.save(588431, highBitGid, raw))
        assertTrue(File(dir, "588431_14000000000000000000.manifest").isFile)
        assertArrayEquals(raw, cache.load(588431, highBitGid)?.bytes)

        // Legacy signed cache filenames remain readable and removable.
        val legacyDir = tmp.newFolder("manifest-cache-legacy")
        val legacyFile = File(legacyDir, "588431_$highBitGid.manifest").apply { writeBytes(raw) }
        val legacyCache = SteamManifestCache(legacyDir)
        assertArrayEquals(raw, legacyCache.load(588431, highBitGid)?.bytes)
        legacyCache.remove(588431, highBitGid)
        assertFalse(legacyFile.exists())

        val branch = SteamBranchSpec(
            name = "public",
            buildId = "42",
            isDefault = true,
            depots = listOf(SteamDepotSpec(588431, 588430, highBitGid, 1024L, 512L)),
        )
        assertEquals("b:42;588431:14000000000000000000", branch.buildToken)
        assertEquals(mapOf(588431 to highBitGid), SteamLaunchResolver.parseInstalledManifests(branch.buildToken))
        assertEquals(
            mapOf(588431 to highBitGid),
            SteamLaunchResolver.parseInstalledManifests("b:42;588431:$highBitGid"),
        )
    }

    @Test
    fun launchResolverSanitizesPathsParsesTokensAndPicksFallbackExe() {
        assertEquals("bin/game.exe", SteamLaunchResolver.sanitizeRelPath("\\bin\\\\game.exe"))
        assertNull(SteamLaunchResolver.sanitizeRelPath("../evil.exe"))
        assertNull(SteamLaunchResolver.sanitizeRelPath("C:/Windows/cmd.exe"))

        assertEquals(
            mapOf(367521 to 1111L, 367523 to 9001L),
            SteamLaunchResolver.parseInstalledManifests("b:42;367521:1111,367523:9001"),
        )
        assertEquals("schinese", SteamLaunchResolver.steamLanguageForLocale("zh-CN"))
        assertEquals("tchinese", SteamLaunchResolver.steamLanguageForLocale("zh-TW"))
        assertEquals("tchinese", SteamLaunchResolver.steamLanguageForLocale("zh_HK"))
        assertEquals("latam", SteamLaunchResolver.steamLanguageForLocale("es-MX"))
        assertEquals("brazilian", SteamLaunchResolver.steamLanguageForLocale("pt_BR"))
        assertEquals("ukrainian", SteamLaunchResolver.steamLanguageForLocale("uk-UA"))
        assertEquals("norwegian", SteamLaunchResolver.steamLanguageForLocale("nb-NO"))
        assertEquals("indonesian", SteamLaunchResolver.steamLanguageForLocale("in-ID"))
        assertEquals(listOf("-windowed", "--lang=zh"), SteamLaunchResolver.splitArgs("\"-windowed\" '--lang=zh'"))

        val targets = SteamLaunchResolver.resolveLaunchTargets(
            launchEntries = emptyList(),
            gameTitle = "Hollow Knight",
            installedFiles = listOf("unins000.exe", "CrashHandler.exe", "hollow_knight.exe"),
            installedDirs = emptySet(),
        )
        assertEquals(1, targets.size)
        assertEquals("hollow_knight.exe", targets.first().exeRelPath)
        assertTrue(targets.first().primary)
    }

    @Test
    fun depotSelectorFiltersLanguageAndArchPerDlcGroupWithoutDroppingSingleLanguagePacks() {
        val depots = listOf(
            // Base game: neutral + 64-bit + 32-bit + english + schinese
            SteamDepotSpec(100, 1, 1L, 100L, 50L),
            SteamDepotSpec(101, 1, 2L, 100L, 50L, osArch = "64"),
            SteamDepotSpec(102, 1, 3L, 100L, 50L, osArch = "32"),
            SteamDepotSpec(103, 1, 4L, 100L, 50L, language = "english"),
            SteamDepotSpec(104, 1, 5L, 100L, 50L, language = "schinese"),
            // DLC 500: only has english + french (no schinese) -> schinese user must still keep english
            SteamDepotSpec(201, 1, 6L, 100L, 50L, language = "english", dlcAppId = 500),
            SteamDepotSpec(202, 1, 7L, 100L, 50L, language = "french", dlcAppId = 500),
            // DLC 600: only ships polish (no preferred or english) -> must NOT drop the sole pack
            SteamDepotSpec(301, 1, 8L, 100L, 50L, language = "polish", dlcAppId = 600),
        )

        val zhCn = DepotSelector.filter(depots, preferredLanguage = "schinese", preferredArch = "64")
        assertEquals(setOf(100, 101, 104, 201, 301), zhCn.map { it.depotId }.toSet())

        // tchinese falls back to schinese for base game before english.
        val zhTw = DepotSelector.filter(depots, preferredLanguage = "tchinese", preferredArch = "64")
        assertEquals(setOf(100, 101, 104, 201, 301), zhTw.map { it.depotId }.toSet())

        // french user gets base english (fallback) + DLC 500 french + DLC 600 polish.
        val fr = DepotSelector.filter(depots, preferredLanguage = "french", preferredArch = "64")
        assertEquals(setOf(100, 101, 103, 202, 301), fr.map { it.depotId }.toSet())
    }

    @Test
    fun storeSearchResolvesLocalizedCountryAndParsesInfiniteSearchHtml() {
        assertEquals(StoreSearchLocale("schinese", "CN"), SteamStoreSearch.resolveLocale("戴森球", "zh-CN"))
        assertEquals(StoreSearchLocale("schinese", "CN"), SteamStoreSearch.resolveLocale("戴森球", "en-US"))
        assertEquals(StoreSearchLocale("tchinese", "TW"), SteamStoreSearch.resolveLocale("戴森球", "zh-TW"))
        assertEquals(StoreSearchLocale("japanese", "JP"), SteamStoreSearch.resolveLocale("エルデンリング", "en-US"))
        assertEquals(StoreSearchLocale("koreana", "KR"), SteamStoreSearch.resolveLocale("던전", "en-US"))
        assertEquals(StoreSearchLocale("schinese", "CN"), SteamStoreSearch.resolveLocale("Hollow Knight", "zh-CN"))
        assertEquals(StoreSearchLocale("english", "US"), SteamStoreSearch.resolveLocale("Hollow Knight", "en-US"))

        val html = """
            <a data-ds-appid="1366540" class="search_result_row ds_collapse_flag">
              <div class="search_capsule"><img src="https://cdn.example/1366540.jpg"></div>
              <div class="search_name"><span class="title">戴森球计划 &amp; More</span></div>
              <div class="search_platforms"><span class="platform_img win"></span></div>
              <div class="search_price_discount_combined" data-price-final="5600">
                <div class="discount_final_price">¥56.00</div>
              </div>
            </a>
            <a data-ds-appid="588430" class="search_result_row ds_collapse_flag">
              <div class="search_capsule"><img src="https://cdn.example/588430.jpg"></div>
              <div class="search_name"><span class="title">Fallout Shelter</span></div>
              <div class="search_platforms"><span class="platform_img win"></span></div>
              <div class="search_price_discount_combined" data-price-final="0">
                <div class="discount_final_price free">免费</div>
              </div>
            </a>
            <a data-ds-appid="999999" class="search_result_row ds_collapse_flag">
              <div class="search_name"><span class="title">Mac Only App</span></div>
              <div class="search_platforms"><span class="platform_img mac"></span></div>
              <div class="search_price_discount_combined" data-price-final="0"></div>
            </a>
        """.trimIndent()
        val payload = org.json.JSONObject().apply {
            put("success", 1)
            put("total_count", 50)
            put("results_html", html)
        }.toString()

        val page = SteamStoreSearch.parseInfiniteSearchJson(payload, requestedStart = 0)
        assertNotNull(page)
        assertEquals(50, page!!.totalCount)
        assertEquals(3, page.nextStart)
        assertEquals(3, page.items.size)

        val dsp = page.items[0]
        assertEquals(1366540, dsp.appId)
        assertEquals("戴森球计划 & More", dsp.title)
        assertEquals("¥56.00", dsp.priceDisplay)
        assertFalse(dsp.isFree)
        assertTrue(dsp.windowsSupported)
        assertEquals("https://cdn.example/1366540.jpg", dsp.coverUrl)

        val fs = page.items[1]
        assertEquals(588430, fs.appId)
        assertTrue(fs.isFree)
        assertNull(fs.priceDisplay)

        val mac = page.items[2]
        assertFalse(mac.windowsSupported)
        assertFalse(mac.isFree)
        assertNull(mac.priceDisplay)
    }

    @Test
    fun inferBinaryArchAndResolveLaunchTargetsClassifyX86AndX64Accurately() {
        // 1. Explicit launchEntry.osArch wins immediately.
        val entries = listOf(
            SteamLaunchEntry("bin/game32.exe", "bin", emptyList(), "32-bit", "default", "32"),
            SteamLaunchEntry("bin/game64.exe", "bin", emptyList(), "64-bit", "default", "64"),
        )
        assertEquals(
            SteamBinaryArch.X86,
            SteamLaunchResolver.inferBinaryArch(exeRelPath = "bin/game32.exe", launchEntries = entries),
        )
        assertEquals(
            SteamBinaryArch.X64,
            SteamLaunchResolver.inferBinaryArch(exeRelPath = "bin/game64.exe", launchEntries = entries),
        )

        // 2. Binding of Isaac case: no osArch metadata, steam_api.dll next to exe -> X86.
        assertEquals(
            SteamBinaryArch.X86,
            SteamLaunchResolver.inferBinaryArch(
                exeRelPath = "isaac-ng.exe",
                installedFiles = listOf("isaac-ng.exe", "steam_api.dll", "resources/packed/afterbirth.a"),
            ),
        )

        // 3. Same-directory steam_api64.dll beats unrelated redist steam_api.dll elsewhere.
        assertEquals(
            SteamBinaryArch.X64,
            SteamLaunchResolver.inferBinaryArch(
                exeRelPath = "bin/x64/witcher3.exe",
                installedFiles = listOf(
                    "bin/x64/witcher3.exe",
                    "bin/x64/steam_api64.dll",
                    "REDlauncher/steam_api.dll",
                ),
            ),
        )

        // 4. Whole-tree unambiguous steam_api64.dll (Unity Plugins layout) -> X64.
        assertEquals(
            SteamBinaryArch.X64,
            SteamLaunchResolver.inferBinaryArch(
                exeRelPath = "FalloutShelter.exe",
                installedFiles = listOf(
                    "FalloutShelter.exe",
                    "FalloutShelter_Data/Plugins/steam_api64.dll",
                ),
            ),
        )

        // 5. Ambiguous dual-arch steam_api DLLs fall back to depot osArch.
        assertEquals(
            SteamBinaryArch.X64,
            SteamLaunchResolver.inferBinaryArch(
                exeRelPath = "Game.exe",
                installedFiles = listOf(
                    "Game.exe",
                    "Plugins/x86/steam_api.dll",
                    "Plugins/x86_64/steam_api64.dll",
                ),
                depots = listOf(SteamDepotSpec(1, 10, 1L, 100L, 50L, osArch = "64")),
            ),
        )

        // 6. resolveLaunchTargets carries inferred binaryArch onto SteamLaunchTarget.
        val targets = SteamLaunchResolver.resolveLaunchTargets(
            launchEntries = listOf(SteamLaunchEntry("isaac-ng.exe", null, emptyList(), "Isaac", "default", null)),
            gameTitle = "The Binding of Isaac: Rebirth",
            installedFiles = listOf("isaac-ng.exe", "steam_api.dll"),
            installedDirs = emptySet(),
        )
        assertEquals(1, targets.size)
        assertEquals(SteamBinaryArch.X86, targets.first().binaryArch)

        // 7. PE header detection resolves 32-bit/64-bit EXEs with no PICS osArch or steam_api DLLs (e.g. DDLC).
        fun makePeHeader(machine: Int): ByteArray {
            val bytes = ByteArray(0x88)
            bytes[0] = 'M'.code.toByte()
            bytes[1] = 'Z'.code.toByte()
            bytes[60] = 0x80.toByte()
            bytes[0x80] = 'P'.code.toByte()
            bytes[0x81] = 'E'.code.toByte()
            bytes[0x84] = (machine and 0xFF).toByte()
            bytes[0x85] = ((machine ushr 8) and 0xFF).toByte()
            return bytes
        }
        fun readerOf(data: ByteArray): (Long, Int) -> ByteArray? = { off, len ->
            val start = off.toInt()
            if (start < 0 || start + len > data.size) null else data.copyOfRange(start, start + len)
        }
        assertEquals(SteamBinaryArch.X86, SteamLaunchResolver.detectPeBinaryArch(readerOf(makePeHeader(0x014C))))
        assertEquals(SteamBinaryArch.X64, SteamLaunchResolver.detectPeBinaryArch(readerOf(makePeHeader(0x8664))))
        assertEquals(SteamBinaryArch.X64, SteamLaunchResolver.detectPeBinaryArch(readerOf(makePeHeader(0xAA64))))
        assertEquals(SteamBinaryArch.X64, SteamLaunchResolver.detectPeBinaryArch(readerOf(makePeHeader(0xA641))))
        assertEquals(null, SteamLaunchResolver.detectPeBinaryArch(readerOf("not-a-pe".toByteArray())))

        val ddlcTargets = SteamLaunchResolver.resolveLaunchTargets(
            launchEntries = listOf(SteamLaunchEntry("DDLC.exe", null, emptyList(), "DDLC", "default", null)),
            gameTitle = "Doki Doki Literature Club!",
            installedFiles = listOf("DDLC.exe", "renpy/common/00start.rpy"),
            installedDirs = setOf("renpy", "renpy/common"),
            peArchReader = { path ->
                if (path == "DDLC.exe") SteamLaunchResolver.detectPeBinaryArch(readerOf(makePeHeader(0x014C))) else null
            },
        )
        assertEquals(SteamBinaryArch.X86, ddlcTargets.single().binaryArch)
    }

    @Test
    fun downloaderHandlesCaseInsensitiveMergeEmptyDirsDlcSkipDeltaAndVerify() {
        val gameDir = tmp.newFolder("game-root")
        val checkpointsDir = tmp.newFolder("checkpoints")
        val exeBytes = "MZ\u0000\u0000fake-windows-binary-v1".repeat(200).toByteArray(Charsets.UTF_8)
        val basePak = "BASE_PAK_V1_".repeat(200).toByteArray(Charsets.UTF_8)
        val patchPak = "PATCHED_PAK_OVERRIDE_".repeat(220).toByteArray(Charsets.UTF_8)
        val langDat = "LANG_DATA_".repeat(150).toByteArray(Charsets.UTF_8)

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
            .copy(ownedDlcIds = setOf(1098, 1099))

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
            assertEquals(setOf(1098), result.installedDlcIds)
            assertArrayEquals(exeBytes, File(gameDir, "bin/game.exe").readBytes())
            assertArrayEquals(patchPak, File(gameDir, "Data/pack.dat").readBytes())
            assertArrayEquals(langDat, File(gameDir, "Data/lang.dat").readBytes())
            assertTrue("Empty manifest dir should be materialized", File(gameDir, "Logs/crash").isDirectory)
            assertEquals(0, source.activeDownloadCount.get())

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

    @Test
    fun downloaderSkipsInaccessibleNonDlcDepotWhenBaseDepotSucceeds() {
        val gameDir = tmp.newFolder("press-depot-game")
        val checkpointsDir = tmp.newFolder("press-depot-ckpt")
        val exeBytes = "MZpress-depot-retail-exe".repeat(40).toByteArray(Charsets.UTF_8)
        val retailDepot = buildMockDepotPlan(
            depotId = 588651,
            appId = 588650,
            manifestGid = 6188834083785799549L,
            files = mapOf("deadcells.exe" to exeBytes),
            chunkSize = 512,
        )
        val source = FakeDepotSource(
            initial = mapOf((588651 to 6188834083785799549L) to retailDepot),
            // No public key exists for the "For Press" depot 1046441; it is not flagged DLC.
            deniedDepots = setOf(1046441),
        )
        val branch = SteamBranchSpec(
            name = "public",
            buildId = "1",
            isDefault = true,
            depots = listOf(
                SteamDepotSpec(1046441, 588650, 5312714623313642557L, 2088571210L, 1936868288L),
                SteamDepotSpec(588651, 588650, 6188834083785799549L, exeBytes.size.toLong(), 0L),
            ),
        )
        val game = mockGame(588650, "Dead Cells", branch, "deadcells.exe", null)
        val taskExec = Executors.newCachedThreadPool()
        val chunkExec = Executors.newFixedThreadPool(2)
        val downloader = SteamDepotDownloader(
            taskExecutor = taskExec,
            chunkExecutor = chunkExec,
            depotSource = source,
            checkpointStore = FileChunkCheckpointStore(checkpointsDir),
            maxConcurrentChunks = 2,
        )
        try {
            val listener = RecordingListener()
            downloader.start("t-press", game, branch, LocalDirectoryFileSink(gameDir), listener)
            val result = listener.awaitResult()
            assertEquals("deadcells.exe", result.launchTargets.first().exeRelPath)
            assertArrayEquals(exeBytes, File(gameDir, "deadcells.exe").readBytes())
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun downloaderTruncatesStaleLargerPartFilesOnSingleAndMultiChunkPaths() {
        val gameDir = tmp.newFolder("stale-part-game")
        val checkpointsDir = tmp.newFolder("stale-part-ckpt")
        val singlePayload = "small-v2".toByteArray()
        val multiPayload = ByteArray(2500) { (it * 7 + 1).toByte() }
        val depot = buildMockDepotPlan(
            depotId = 2001,
            appId = 2000,
            manifestGid = 1L,
            files = mapOf("single.exe" to singlePayload, "multi.bin" to multiPayload),
            chunkSize = 1024,
        )
        // Pre-seed oversized stale .part files in staging to simulate an aborted earlier update.
        File(gameDir, ".steam_staging/single.exe.part").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(4096) { 0x7F })
        }
        File(gameDir, ".steam_staging/multi.bin.part").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(8192) { 0x7E })
        }

        val source = FakeDepotSource(initial = mapOf((2001 to 1L) to depot))
        val branch = SteamBranchSpec(
            name = "public",
            buildId = "1",
            isDefault = true,
            depots = listOf(SteamDepotSpec(2001, 2000, 1L, (singlePayload.size + multiPayload.size).toLong(), 0L)),
        )
        val game = mockGame(2000, "Stale Part Game", branch, "single.exe", null)
        val taskExec = Executors.newCachedThreadPool()
        val chunkExec = Executors.newFixedThreadPool(2)
        val downloader = SteamDepotDownloader(
            taskExecutor = taskExec,
            chunkExecutor = chunkExec,
            depotSource = source,
            checkpointStore = FileChunkCheckpointStore(checkpointsDir),
            maxConcurrentChunks = 2,
        )
        try {
            val listener = RecordingListener()
            downloader.start("t-stale", game, branch, LocalDirectoryFileSink(gameDir), listener)
            listener.awaitResult()
            assertArrayEquals(singlePayload, File(gameDir, "single.exe").readBytes())
            assertArrayEquals(multiPayload, File(gameDir, "multi.bin").readBytes())
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun downloaderDeltaUpdateReusesMatchingChunksAndPrunesObsoleteManifestFilesOnly() {
        val gameDir = tmp.newFolder("delta-game-root")
        val checkpointsDir = tmp.newFolder("delta-checkpoints")
        val exeBytes = "MZ\u0000\u0000game-main-exe-v1".repeat(80).toByteArray(Charsets.UTF_8)
        val chunk0 = ByteArray(1024) { (it and 0xFF).toByte() }
        val chunk1 = ByteArray(1024) { ((it * 3 + 7) and 0xFF).toByte() }
        val chunk2V1 = ByteArray(1024) { ((it * 5 + 13) and 0xFF).toByte() }
        val chunk2V2 = ByteArray(1024) { ((it * 11 + 29) and 0xFF).toByte() }
        val chunk3 = ByteArray(1024) { ((it * 7 + 19) and 0xFF).toByte() }
        val pakV1 = chunk0 + chunk1 + chunk2V1 + chunk3
        val pakV2 = chunk0 + chunk1 + chunk2V2 + chunk3
        val obsoleteDll = "OLD_PLUGIN_DLL".repeat(20).toByteArray(Charsets.UTF_8)
        val stableAudio = "UNCHANGED_AUDIO_DEPOT".repeat(40).toByteArray(Charsets.UTF_8)

        val depot1V1 = buildMockDepotPlan(
            depotId = 2001,
            appId = 2000,
            manifestGid = 100L,
            files = mapOf(
                "game.exe" to exeBytes,
                "data/world.pak" to pakV1,
                "legacy/old.dll" to obsoleteDll,
            ),
            chunkSize = 1024,
        )
        val depot2Stable = buildMockDepotPlan(
            depotId = 2002,
            appId = 2000,
            manifestGid = 200L,
            files = mapOf("audio/theme.ogg" to stableAudio),
            chunkSize = 1024,
        )
        val depot1V2 = buildMockDepotPlan(
            depotId = 2001,
            appId = 2000,
            manifestGid = 101L,
            files = mapOf(
                "game.exe" to exeBytes,
                "data/world.pak" to pakV2,
            ),
            chunkSize = 1024,
        )
        val source = FakeDepotSource(
            initial = mapOf(
                (2001 to 100L) to depot1V1,
                (2002 to 200L) to depot2Stable,
                (2001 to 101L) to depot1V2,
            ),
        )
        val branchV1 = SteamBranchSpec(
            name = "public",
            buildId = "10",
            isDefault = true,
            depots = listOf(
                SteamDepotSpec(2001, 2000, 100L, (exeBytes.size + pakV1.size + obsoleteDll.size).toLong(), 0L),
                SteamDepotSpec(2002, 2000, 200L, stableAudio.size.toLong(), 0L),
            ),
        )
        val branchV2 = SteamBranchSpec(
            name = "public",
            buildId = "11",
            isDefault = true,
            depots = listOf(
                SteamDepotSpec(2001, 2000, 101L, (exeBytes.size + pakV2.size).toLong(), 0L),
                SteamDepotSpec(2002, 2000, 200L, stableAudio.size.toLong(), 0L),
            ),
        )
        val gameV1 = mockGame(2000, "Delta Game", branchV1, "game.exe", null)
        val gameV2 = mockGame(2000, "Delta Game", branchV2, "game.exe", null)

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
            val l1 = RecordingListener()
            downloader.start("d-1", gameV1, branchV1, sink, l1)
            val res1 = l1.awaitResult()
            assertTrue(File(gameDir, "legacy/old.dll").isFile)
            assertTrue(File(gameDir, "audio/theme.ogg").isFile)

            // Simulate user-created mod/config file inside gameDir: must NEVER be deleted by updates.
            val userConfig = File(gameDir, "mods/user_settings.ini").apply {
                parentFile!!.mkdirs()
                writeText("volume=0.8")
            }

            val chunksBeforeUpdate = source.downloadedChunks.get()
            val l2 = RecordingListener()
            downloader.start(
                taskId = "d-2",
                game = gameV2,
                branch = branchV2,
                sink = sink,
                listener = l2,
                installedToken = branchV1.buildToken,
                previousFilesByDepot = res1.installedFilesByDepot,
            )
            val res2 = l2.awaitResult()

            // Only the 1 modified chunk in data/world.pak should be downloaded from CDN (3 of 4 reused locally!).
            val deltaChunksDownloaded = source.downloadedChunks.get() - chunksBeforeUpdate
            assertEquals(1, deltaChunksDownloaded)
            assertArrayEquals(pakV2, File(gameDir, "data/world.pak").readBytes())

            // Obsolete manifest file & its now-empty parent dir are pruned; stable depot & user mod stay intact.
            assertFalse("Obsolete file should be removed", File(gameDir, "legacy/old.dll").exists())
            assertFalse("Now-empty legacy dir should be pruned", File(gameDir, "legacy").exists())
            assertTrue("Unchanged depot file must survive", File(gameDir, "audio/theme.ogg").isFile)
            assertTrue("User mod/config must never be pruned", userConfig.isFile)
            assertEquals(
                setOf("game.exe", "data/world.pak"),
                res2.installedFilesByDepot[2001],
            )
            assertEquals(
                setOf("audio/theme.ogg"),
                res2.installedFilesByDepot[2002],
            )
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun pipelineKeepsChunksSaturatedAcrossFilesAndFinalizesEachFileOnce() {
        val rnd = java.util.Random(42)
        val files = LinkedHashMap<String, ByteArray>()
        files["Game.exe"] = ByteArray(300).also(rnd::nextBytes)
        repeat(12) { i -> files["data/pak$i.bin"] = ByteArray(2100 + i * 17).also(rnd::nextBytes) }
        repeat(40) { i -> files["cfg/small$i.ini"] = ByteArray(100 + i).also(rnd::nextBytes) }
        files["empty.txt"] = ByteArray(0)
        val bundle = buildMockDepotPlan(depotId = 7001, appId = 7000, manifestGid = 1L, files = files, chunkSize = 1024)
        val multiChunkHexes = bundle.plan.files.filter { it.chunks.size > 1 }
            .flatMapTo(HashSet()) { f -> f.chunks.map { SteamChunkCodec.hex(it.chunkIdSha1) } }
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val source = object : SteamDepotSource {
            override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String) = bundle.plan

            override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec): ByteArray {
                val hex = SteamChunkCodec.hex(chunk.chunkIdSha1)
                if (hex !in multiChunkHexes) return bundle.chunksByHex.getValue(hex).copyOf()
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                try {
                    Thread.sleep(15)
                    return bundle.chunksByHex.getValue(hex).copyOf()
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val gameDir = tmp.newFolder("pipeline-game")
        val sink = CountingSink(LocalDirectoryFileSink(gameDir))
        val branch = singleDepotBranch(7001, 7000, bundle)
        val game = mockGame(7000, "Pipeline", branch, "Game.exe", null)
        val taskExec = Executors.newSingleThreadExecutor()
        val chunkExec = Executors.newFixedThreadPool(16)
        try {
            val downloader = SteamDepotDownloader(
                taskExecutor = taskExec,
                chunkExecutor = chunkExec,
                depotSource = source,
                checkpointStore = FileChunkCheckpointStore(tmp.newFolder("pipeline-ckpt")),
                maxConcurrentChunks = 6,
            )
            val listener = RecordingListener()
            downloader.start("t-pipeline", game, branch, sink, listener)
            listener.awaitResult()

            for ((path, content) in files) {
                assertArrayEquals(path, content, File(gameDir, path).readBytes())
            }
            val nonEmpty = files.filterValues { it.isNotEmpty() }.keys
            assertEquals(nonEmpty, sink.renames.keys)
            assertTrue("Every file must be finalized exactly once", sink.renames.values.all { it.get() == 1 })
            assertEquals(0, sink.openSessions.get())
            assertTrue(
                "Chunk downloads must overlap across files (max=${maxActive.get()})",
                maxActive.get() > 3,
            )
            assertFalse(File(gameDir, SteamDepotDownloader.STAGING_ROOT).exists())
            assertEquals(DepotDownloadStatus.VERIFYING, listener.statuses.last())
            val last = listener.progress.last()
            assertEquals(last.bytesTotal, last.bytesDone)
            assertEquals(files.size, last.filesDone)
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun downloaderReportsVerifyingWhileFinalizingAfterAllChunksLand() {
        val rnd = java.util.Random(7)
        val files = linkedMapOf(
            "Game.exe" to ByteArray(200).also(rnd::nextBytes),
            "big.bin" to ByteArray(4 * 1024).also(rnd::nextBytes),
        )
        val bundle = buildMockDepotPlan(depotId = 7101, appId = 7100, manifestGid = 1L, files = files, chunkSize = 1024)
        val source = FakeDepotSource(initial = mapOf((7101 to 1L) to bundle))
        val gameDir = tmp.newFolder("verifying-game")
        val shaGate = CountDownLatch(1)
        val sink = CountingSink(LocalDirectoryFileSink(gameDir), partShaGate = shaGate)
        val branch = singleDepotBranch(7101, 7100, bundle)
        val game = mockGame(7100, "Verifying", branch, "Game.exe", null)
        val taskExec = Executors.newSingleThreadExecutor()
        val chunkExec = Executors.newFixedThreadPool(4)
        try {
            val downloader = SteamDepotDownloader(
                taskExecutor = taskExec,
                chunkExecutor = chunkExec,
                depotSource = source,
                checkpointStore = FileChunkCheckpointStore(tmp.newFolder("verifying-ckpt")),
                maxConcurrentChunks = 4,
            )
            val listener = RecordingListener()
            val handle = downloader.start("t-verifying", game, branch, sink, listener)

            val deadline = System.currentTimeMillis() + 5_000L
            while (handle.currentStatus() != DepotDownloadStatus.VERIFYING && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(DepotDownloadStatus.VERIFYING, handle.currentStatus())
            assertTrue(DepotDownloadStatus.RUNNING in listener.statuses)
            assertEquals(DepotDownloadStatus.VERIFYING, listener.statuses.last())
            assertFalse(handle.isTerminal())
            val atVerify = listener.progress.last()
            assertEquals(atVerify.bytesTotal, atVerify.bytesDone)
            assertEquals(1, atVerify.filesDone)

            shaGate.countDown()
            listener.awaitResult()
            assertEquals(DepotDownloadStatus.DONE, handle.currentStatus())
            assertEquals(files.size, listener.progress.last().filesDone)
            assertArrayEquals(files.getValue("big.bin"), File(gameDir, "big.bin").readBytes())
        } finally {
            shaGate.countDown()
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun pipelineCancellationClosesAllSessionsAndStopsScheduling() {
        val rnd = java.util.Random(11)
        val files = LinkedHashMap<String, ByteArray>()
        files["Game.exe"] = ByteArray(200).also(rnd::nextBytes)
        repeat(8) { i -> files["data/pak$i.bin"] = ByteArray(3000 + i).also(rnd::nextBytes) }
        val bundle = buildMockDepotPlan(depotId = 7201, appId = 7200, manifestGid = 1L, files = files, chunkSize = 1024)
        val started = CountDownLatch(4)
        val gate = CountDownLatch(1)
        val downloads = AtomicInteger(0)
        val source = object : SteamDepotSource {
            override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String) = bundle.plan

            override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec) =
                downloadChunk(plan, chunk) { false }

            override fun downloadChunk(
                plan: DepotDownloadPlan,
                chunk: DepotChunkSpec,
                isCancelled: () -> Boolean,
            ): ByteArray {
                downloads.incrementAndGet()
                started.countDown()
                gate.await(5, TimeUnit.SECONDS)
                if (isCancelled()) throw java.util.concurrent.CancellationException("cancelled")
                return bundle.chunksByHex.getValue(SteamChunkCodec.hex(chunk.chunkIdSha1)).copyOf()
            }
        }
        val gameDir = tmp.newFolder("cancel-game")
        val sink = CountingSink(LocalDirectoryFileSink(gameDir))
        val checkpoints = FileChunkCheckpointStore(tmp.newFolder("cancel-ckpt"))
        val branch = singleDepotBranch(7201, 7200, bundle)
        val game = mockGame(7200, "Cancel", branch, "Game.exe", null)
        val taskExec = Executors.newSingleThreadExecutor()
        val chunkExec = Executors.newFixedThreadPool(8)
        try {
            val downloader = SteamDepotDownloader(
                taskExecutor = taskExec,
                chunkExecutor = chunkExec,
                depotSource = source,
                checkpointStore = checkpoints,
                maxConcurrentChunks = 4,
            )
            val listener = RecordingListener()
            val handle = downloader.start("t-cancel", game, branch, sink, listener)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            handle.cancel()
            gate.countDown()
            assertTrue(listener.awaitTerminal())
            assertTrue(listener.cancelled)
            chunkExec.shutdown()
            assertTrue(chunkExec.awaitTermination(5, TimeUnit.SECONDS))

            assertEquals(0, sink.openSessions.get())
            val totalChunks = bundle.plan.files.sumOf { it.chunks.size }
            assertTrue("Scheduling must stop after cancel (${downloads.get()})", downloads.get() < totalChunks)
            assertTrue(sink.renames.keys.none { it.startsWith("data/") })
            assertTrue(checkpoints.loadCompletedChunks("t-cancel").isEmpty())
        } finally {
            gate.countDown()
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    @Test
    fun pipelineFailureCheckpointsPartialFilesAndResumeDownloadsOnlyMissingChunks() {
        val rnd = java.util.Random(23)
        val files = LinkedHashMap<String, ByteArray>()
        files["Game.exe"] = ByteArray(200).also(rnd::nextBytes)
        repeat(6) { i -> files["data/pak$i.bin"] = ByteArray(4096 - i * 10).also(rnd::nextBytes) }
        val bundle = buildMockDepotPlan(depotId = 7301, appId = 7300, manifestGid = 1L, files = files, chunkSize = 1024)
        // The smallest multi-chunk file is scheduled last: fail its final chunk once.
        val failHex = SteamChunkCodec.hex(
            bundle.plan.files.first { it.relPath == "data/pak5.bin" }.chunks.last().chunkIdSha1,
        )
        val failedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val downloads = AtomicInteger(0)
        val source = object : SteamDepotSource {
            override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String) = bundle.plan

            override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec): ByteArray {
                val hex = SteamChunkCodec.hex(chunk.chunkIdSha1)
                if (hex == failHex && failedOnce.compareAndSet(false, true)) throw IOException("injected")
                downloads.incrementAndGet()
                return bundle.chunksByHex.getValue(hex).copyOf()
            }
        }
        val gameDir = tmp.newFolder("resume-game")
        val sink = CountingSink(LocalDirectoryFileSink(gameDir))
        val checkpoints = FileChunkCheckpointStore(tmp.newFolder("resume-ckpt"))
        val branch = singleDepotBranch(7301, 7300, bundle)
        val game = mockGame(7300, "Resume", branch, "Game.exe", null)
        val taskExec = Executors.newSingleThreadExecutor()
        val chunkExec = Executors.newFixedThreadPool(8)
        try {
            val downloader = SteamDepotDownloader(
                taskExecutor = taskExec,
                chunkExecutor = chunkExec,
                depotSource = source,
                checkpointStore = checkpoints,
                maxConcurrentChunks = 4,
            )
            val first = RecordingListener()
            downloader.start("t-resume", game, branch, sink, first)
            assertTrue(first.awaitTerminal())
            assertFalse(first.cancelled)
            assertEquals(0, sink.openSessions.get())

            val beforeResume = downloads.get()
            val second = RecordingListener()
            downloader.start("t-resume", game, branch, sink, second)
            second.awaitResult()
            val resumed = downloads.get() - beforeResume
            val totalChunks = bundle.plan.files.sumOf { it.chunks.size }
            assertTrue("Resume must skip finished chunks ($resumed of $totalChunks)", resumed in 1 until totalChunks)
            for ((path, content) in files) {
                assertArrayEquals(path, content, File(gameDir, path).readBytes())
            }
            assertEquals(0, sink.openSessions.get())
        } finally {
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    // --- Helpers ---

    private fun singleDepotBranch(depotId: Int, appId: Int, bundle: MockDepotBundle) = SteamBranchSpec(
        name = "public",
        buildId = "1",
        isDefault = true,
        depots = listOf(SteamDepotSpec(depotId, appId, bundle.plan.manifestGid, bundle.plan.totalUncompressedSize, 0L)),
    )

    /** Sink wrapper that counts renames and open write sessions and can hold staged SHA-1 checks. */
    private class CountingSink(private val inner: DepotFileSink, private val partShaGate: CountDownLatch? = null) :
        DepotFileSink by inner {
        val renames = ConcurrentHashMap<String, AtomicInteger>()
        val openSessions = AtomicInteger(0)

        override fun rename(fromRel: String, toRel: String): Boolean {
            renames.computeIfAbsent(toRel) { AtomicInteger() }.incrementAndGet()
            return inner.rename(fromRel, toRel)
        }

        override fun openWriteSession(relPath: String): DepotWriteSession {
            val session = inner.openWriteSession(relPath)
            openSessions.incrementAndGet()
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            return object : DepotWriteSession {
                override fun writeAt(offset: Long, data: ByteArray) = session.writeAt(offset, data)

                override fun close() {
                    session.close()
                    if (closed.compareAndSet(false, true)) openSessions.decrementAndGet()
                }
            }
        }

        override fun computeSha1(relPath: String): ByteArray? {
            if (relPath.endsWith(".part")) partShaGate?.await(10, TimeUnit.SECONDS)
            return inner.computeSha1(relPath)
        }
    }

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

    @Test
    fun concurrentPauseAndResumePreservesRunningBaseStatusAndCancelsInFlightChunks() {
        val bigFile = ByteArray(16 * 1024) { (it * 31).toByte() }
        val exeBytes = ByteArray(128) { 0x4D }
        val bundle = buildMockDepotPlan(
            depotId = 9001,
            appId = 9000,
            manifestGid = 1L,
            files = mapOf("big.bin" to bigFile, "Game.exe" to exeBytes),
            chunkSize = 1024,
        )
        val firstChunkStarted = CountDownLatch(4)
        val gate = CountDownLatch(1)
        val source = object : SteamDepotSource {
            override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String) = bundle.plan

            override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec) =
                downloadChunk(plan, chunk) { false }

            override fun downloadChunk(
                plan: DepotDownloadPlan,
                chunk: DepotChunkSpec,
                isCancelled: () -> Boolean,
            ): ByteArray {
                firstChunkStarted.countDown()
                gate.await(5, TimeUnit.SECONDS)
                if (isCancelled()) throw java.util.concurrent.CancellationException("cancelled")
                val hex = SteamChunkCodec.hex(chunk.chunkIdSha1)
                return bundle.chunksByHex.getValue(hex).copyOf()
            }
        }
        val dir = tmp.newFolder("pause-resume")
        val taskExec = Executors.newSingleThreadExecutor()
        val chunkExec = Executors.newFixedThreadPool(4)
        try {
            val downloader = SteamDepotDownloader(
                taskExecutor = taskExec,
                chunkExecutor = chunkExec,
                depotSource = source,
                checkpointStore = FileChunkCheckpointStore(tmp.newFolder("pause-checkpoints")),
                maxConcurrentChunks = 4,
            )
            val branch = SteamBranchSpec(
                name = "public",
                buildId = "1",
                isDefault = true,
                depots = listOf(SteamDepotSpec(9001, 9000, 1L, bundle.plan.totalUncompressedSize, 0L)),
            )
            val game = mockGame(9000, "PauseTest", branch, "Game.exe", null)
            val listener = RecordingListener()
            val handle = downloader.start("t-pause", game, branch, LocalDirectoryFileSink(dir), listener)

            assertTrue(firstChunkStarted.await(5, TimeUnit.SECONDS))
            handle.pause()
            assertEquals(DepotDownloadStatus.PAUSED, handle.currentStatus())
            gate.countDown()
            // Resume after concurrent workers hit checkpoint() under pause.
            Thread.sleep(50)
            handle.resume()
            assertEquals(DepotDownloadStatus.RUNNING, handle.currentStatus())

            listener.awaitResult()
            assertEquals(DepotDownloadStatus.DONE, handle.currentStatus())
            val afterPause = listener.statuses.drop(listener.statuses.lastIndexOf(DepotDownloadStatus.PAUSED) + 1)
            assertEquals(
                "PAUSED must not be re-emitted after resume",
                listOf(DepotDownloadStatus.RUNNING, DepotDownloadStatus.VERIFYING),
                afterPause,
            )
        } finally {
            gate.countDown()
            taskExec.shutdownNow()
            chunkExec.shutdownNow()
        }
    }

    private fun buildZipFrame(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("chunk"))
            zos.write(plain)
            zos.closeEntry()
        }
        return out.toByteArray()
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
                val adler = SteamChunkCodec.adler32(slice)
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

    private class RecordingListener : DepotDownloadListener {
        val statuses = CopyOnWriteArrayList<DepotDownloadStatus>()
        val progress = CopyOnWriteArrayList<DepotDownloadProgress>()
        private val latch = CountDownLatch(1)

        @Volatile var cancelled = false

        @Volatile private var result: DepotDownloadResult? = null

        @Volatile private var error: SteamException? = null

        override fun onStatus(status: DepotDownloadStatus) {
            statuses += status
        }

        override fun onProgress(progress: DepotDownloadProgress) {
            this.progress += progress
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
            cancelled = true
            latch.countDown()
        }

        fun awaitTerminal(): Boolean = latch.await(15, TimeUnit.SECONDS)

        fun awaitResult(): DepotDownloadResult {
            assertTrue("Timed out waiting for download completion", latch.await(15, TimeUnit.SECONDS))
            error?.let { throw AssertionError("Expected success but failed: ${it.code} ${it.message}", it) }
            return requireNotNull(result) { "No result emitted" }
        }
    }
}
