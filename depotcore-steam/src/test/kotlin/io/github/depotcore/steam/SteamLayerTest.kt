package io.github.depotcore.steam

import com.sun.net.httpserver.HttpServer
import `in`.dragonbra.javasteam.types.DepotManifest
import `in`.dragonbra.javasteam.types.KeyValue
import `in`.dragonbra.javasteam.util.Adler32
import io.github.depotcore.core.SteamChunkCodec
import io.github.depotcore.core.SteamCompatTier
import io.github.depotcore.core.SteamControllerSupport
import io.github.depotcore.core.SteamLaunchResolver
import io.github.depotcore.core.SteamManifestCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.Base64

class SteamLayerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun pureCoreAdler32MatchesJavaSteamBitForBit() {
        val samples = listOf(
            ByteArray(0),
            "hello steam".toByteArray(Charsets.UTF_8),
            ByteArray(16_384) { (it * 31 + 7).toByte() },
        )
        for (sample in samples) {
            assertEquals(Adler32.calculate(sample), SteamChunkCodec.adler32(sample))
        }
    }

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
                    "publisher" "Team Cherry"
                    "listofdlc" "3675210,3675211"
                }
                "config"
                {
                    "launch"
                    {
                        "0"
                        {
                            "executable" "bin\\hollow_knight.exe"
                            "workingdir" "bin"
                            "arguments" "-windowed --lang=zh"
                            "type" "default"
                            "config" { "oslist" "windows" "osarch" "64" }
                        }
                        "1"
                        {
                            "executable" "hollow_knight_32.exe"
                            "type" "option1"
                            "config" { "oslist" "windows" "osarch" "32" }
                        }
                        "2"
                        {
                            "executable" "hollow_knight.sh"
                            "config" { "oslist" "linux" }
                        }
                    }
                }
                "depots"
                {
                    "367521"
                    {
                        "config" { "oslist" "windows" }
                        "manifests"
                        {
                            "public" { "gid" "1111" "size" "2000" "download" "1000" }
                            "beta" { "gid" "2222" "size" "2100" "download" "1050" }
                        }
                    }
                    "367522"
                    {
                        "config" { "oslist" "linux" }
                        "manifests" { "public" { "gid" "3333" "size" "2000" } }
                    }
                    "367523"
                    {
                        "dlcappid" "3675210"
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "9001" "size" "500" } }
                    }
                    "367524"
                    {
                        "dlcappid" "3675211"
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "9002" "size" "600" } }
                    }
                    "367525"
                    {
                        "depotfromapp" "999999"
                        "config" { "oslist" "windows" }
                    }
                    "228988"
                    {
                        "sharedinstall" "1"
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "777" "size" "100" } }
                    }
                    "branches"
                    {
                        "public" { "buildid" "100" "timeupdated" "1700000000" }
                        "beta" { "buildid" "101" "description" "Public Beta" }
                        "secret" { "buildid" "102" "pwdrequired" "1" }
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
                        "manifests" { "public" { "gid" "5555" "size" "3000" "download" "1500" } }
                    }
                }
            }
        """.trimIndent()

        val mainKv = KeyValue.loadFromString(mainVdf)!!
        val parentKv = KeyValue.loadFromString(parentVdf)!!
        assertEquals(setOf(999999), SteamAppInfoParser.collectDepotFromApps(mainKv["depots"]))

        val parsed = SteamAppInfoParser.parseAppInfo(
            appId = 367520,
            changeNumber = 42,
            root = mainKv,
            ownedAppIds = setOf(367520, 3675210),
            ownedDepotIds = emptySet(),
            preferredLanguage = "schinese",
            externalDepotsByApp = mapOf(999999 to parentKv["depots"]),
        )!!

        assertEquals("Hollow Knight", parsed.title)
        assertEquals("Team Cherry", parsed.developer)
        assertTrue(parsed.owned)
        assertEquals(setOf(3675210), parsed.ownedDlcIds)
        assertTrue(parsed.hasWindowsSupport)
        assertNull(parsed.unsupportedAntiCheat)

        assertEquals(listOf("public", "beta"), parsed.branches.map { it.name })
        val pub = parsed.defaultBranch!!
        assertEquals("public", pub.name)
        assertTrue(pub.isDefault)
        assertEquals(setOf(367521, 367523, 367525), pub.depots.map { it.depotId }.toSet())
        assertEquals(5500L, pub.sizeBytes)
        assertEquals(999999, pub.depots.first { it.depotId == 367525 }.sourceAppId)

        val parsedManifests = SteamLaunchResolver.parseInstalledManifests(pub.buildToken)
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
        assertEquals(setOf(101, 103), dualParsed.defaultBranch!!.depots.map { it.depotId }.toSet())
        assertEquals(1700L, dualParsed.defaultBranch!!.sizeBytes)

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
    fun appInfoParserKeepsSystemDefinedBaseDepotsButSkipsSharedInstall() {
        val vdf = """
            "appinfo"
            {
                "common" { "name" "Portal" "type" "Game" "oslist" "windows,macos,linux" }
                "depots"
                {
                    "401" { "systemdefined" "1" "manifests" { "public" { "gid" "1" "size" "4183764392" } } }
                    "402"
                    {
                        "systemdefined" "1"
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "2" "size" "163282082" } }
                    }
                    "403"
                    {
                        "systemdefined" "1"
                        "config" { "oslist" "macos" }
                        "manifests" { "public" { "gid" "3" "size" "100" } }
                    }
                    "228988"
                    {
                        "sharedinstall" "1"
                        "depotfromapp" "228980"
                        "config" { "oslist" "windows" }
                        "manifests" { "public" { "gid" "4" "size" "100" } }
                    }
                    "branches" { "public" { "buildid" "1" } }
                }
            }
        """.trimIndent()
        val parsed = SteamAppInfoParser.parseAppInfo(
            appId = 400,
            changeNumber = 1,
            root = KeyValue.loadFromString(vdf)!!,
            ownedAppIds = setOf(400),
            ownedDepotIds = emptySet(),
        )!!
        assertEquals(setOf(401, 402), parsed.defaultBranch!!.depots.map { it.depotId }.toSet())
    }

    @Test
    fun appInfoParserSelectsLanguagesIndependentlyForBaseAndDlcDepots() {
        val vdf = """
            "appinfo"
            {
                "common" { "name" "MultiLang RPG" "type" "Game" "oslist" "windows" }
                "extended" { "listofdlc" "901,902" }
                "depots"
                {
                    "100" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "1" "size" "1000" } } }
                    "101" { "config" { "oslist" "windows" "language" "english" } "manifests" { "public" { "gid" "2" "size" "500" } } }
                    "102" { "config" { "oslist" "windows" "language" "schinese" } "manifests" { "public" { "gid" "3" "size" "500" } } }
                    "201" { "dlcappid" "901" "config" { "oslist" "windows" "language" "english" } "manifests" { "public" { "gid" "4" "size" "300" } } }
                    "202" { "dlcappid" "902" "config" { "oslist" "windows" "language" "polish" } "manifests" { "public" { "gid" "5" "size" "300" } } }
                    "branches" { "public" { "buildid" "1" } }
                }
            }
        """.trimIndent()
        val parsed = SteamAppInfoParser.parseAppInfo(
            appId = 777,
            changeNumber = 1,
            root = KeyValue.loadFromString(vdf)!!,
            ownedAppIds = setOf(777, 901, 902),
            ownedDepotIds = emptySet(),
            preferredLanguage = "tchinese",
        )!!
        assertEquals(setOf(100, 102, 201, 202), parsed.defaultBranch!!.depots.map { it.depotId }.toSet())
        assertEquals(setOf(901, 902), parsed.ownedDlcIds)
    }

    @Test
    fun appInfoParserResolvesMultipleDepotsInheritedFromSameParentApp() {
        val parentKv = KeyValue.loadFromString(
            """
            "appinfo"
            {
                "depots"
                {
                    "5001" { "manifests" { "public" { "gid" "111" "size" "1000" } } }
                    "5002" { "manifests" { "public" { "gid" "222" "size" "2000" } } }
                }
            }
            """.trimIndent(),
        )!!
        val childKv = KeyValue.loadFromString(
            """
            "appinfo"
            {
                "common" { "name" "Multi Inherit" "type" "Game" "oslist" "windows" }
                "depots"
                {
                    "5001" { "depotfromapp" "5000" "config" { "oslist" "windows" } }
                    "5002" { "depotfromapp" "5000" "config" { "oslist" "windows" } }
                    "branches" { "public" { "buildid" "99" } }
                }
            }
            """.trimIndent(),
        )!!
        val parsed = SteamAppInfoParser.parseAppInfo(
            appId = 6000,
            changeNumber = 1,
            root = childKv,
            ownedAppIds = setOf(6000),
            ownedDepotIds = emptySet(),
            externalDepotsByApp = mapOf(5000 to parentKv["depots"]),
        )!!
        val pub = parsed.defaultBranch!!
        assertEquals(setOf(5001, 5002), pub.depots.map { it.depotId }.toSet())
        assertEquals(3000L, pub.sizeBytes)
        assertTrue(pub.depots.all { it.sourceAppId == 5000 })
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
        assertEquals(999123, reader.lastChangeNumber())

        reader.setLastChangeNumber(1000500)
        reader.removeAll(listOf(620))
        val reloaded = SteamPicsCache(dir)
        assertNull(reloaded.get(620))
        assertEquals(1000500, reloaded.lastChangeNumber())
    }

    @Test
    fun manifestCacheRoundTripsSerializedDepotManifestAndRejectsMismatch() {
        SteamCryptoInit.ensureInitialized()
        val dir = tmp.newFolder("manifest-cache")
        val cache = SteamManifestCache(dir)
        val manifest = DepotManifest().apply {
            depotID = 588431
            manifestGID = 3728416975799074482L
            totalUncompressedSize = 772437031L
            files = ArrayList()
        }
        val raw = ByteArrayOutputStream().also { manifest.serialize(it) }.toByteArray()

        assertTrue(cache.save(588431, 3728416975799074482L, raw))
        val loaded = JavaSteamDepotSource.decodeCachedManifest(cache, 588431, 3728416975799074482L)
        assertNotNull(loaded)
        assertEquals(588431, loaded!!.depotID)
        assertEquals(3728416975799074482L, loaded.manifestGID)
        assertEquals(772437031L, loaded.totalUncompressedSize)

        assertTrue(cache.save(588431, 99L, raw))
        assertNull(JavaSteamDepotSource.decodeCachedManifest(cache, 588431, 99L))
        assertNull(cache.load(588431, 99L))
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
                    "http://127.0.0.1:1/unreachable.png",
                    "http://127.0.0.1:${server.address.port}/missing.png",
                    "http://127.0.0.1:${server.address.port}/cover.png",
                ),
                out,
            )
            assertTrue(ok)
            assertArrayEquals(fakePng, out.toByteArray())

            val brokenPipe = object : OutputStream() {
                override fun write(b: Int) = throw IOException("EPIPE")
                override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("EPIPE")
            }
            assertFalse(
                client.streamArtwork(
                    listOf("http://127.0.0.1:${server.address.port}/cover.png"),
                    brokenPipe,
                ),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun httpStatusRegexMatchesStatusContextWithoutFalsePositivesOnPortsOrByteCounts() {
        assertEquals(503, JavaSteamDepotSource.parseHttpStatusFromMessage("HTTP 503 Service Unavailable"))
        assertEquals(403, JavaSteamDepotSource.parseHttpStatusFromMessage("HTTP/1.1 403 Forbidden"))
        assertEquals(404, JavaSteamDepotSource.parseHttpStatusFromMessage("Unexpected status code: 404"))
        assertEquals(429, JavaSteamDepotSource.parseHttpStatusFromMessage("response code=429"))
        assertNull(JavaSteamDepotSource.parseHttpStatusFromMessage("Failed connecting to cache1.steamcontent.com:443"))
        assertNull(JavaSteamDepotSource.parseHttpStatusFromMessage("Unexpected decoded chunk length: 512 != 520"))
    }

    @Test
    fun credentialVaultOnlyClearsOnPermanentCryptoOrDataErrors() {
        assertTrue(AndroidKeystoreCredentialVault.isPermanentVaultError(javax.crypto.AEADBadTagException("tag")))
        assertTrue(AndroidKeystoreCredentialVault.isPermanentVaultError(java.security.InvalidKeyException("bad key")))
        assertTrue(AndroidKeystoreCredentialVault.isPermanentVaultError(org.json.JSONException("corrupt")))
        assertTrue(
            AndroidKeystoreCredentialVault.isPermanentVaultError(
                RuntimeException("wrapped", java.security.UnrecoverableKeyException("gone")),
            ),
        )
        assertFalse(
            AndroidKeystoreCredentialVault.isPermanentVaultError(java.security.ProviderException("keystore busy")),
        )
        assertFalse(AndroidKeystoreCredentialVault.isPermanentVaultError(java.security.KeyStoreException("transient")))
        assertFalse(AndroidKeystoreCredentialVault.isPermanentVaultError(RuntimeException("binder hiccup")))
    }

    @Test
    fun appInfoParserExtractsSteamFrameCompatControllerAndDirectTouchHints() {
        val verifiedVdf = """
            "appinfo"
            {
                "common"
                {
                    "name" "Stardew Valley"
                    "type" "Game"
                    "oslist" "windows"
                    "controller_support" "full"
                    "steam_frame_compatibility"
                    {
                        "category" "3"
                        "configuration" { "tso_enable" "0" }
                        "tests"
                        {
                            "0" { "display" "4" "token" "#SteamFrame_TestResult_DefaultControllerConfigFullyFunctional" }
                        }
                    }
                }
                "depots"
                {
                    "413151" { "manifests" { "public" { "gid" "1" "size" "100" } } }
                    "branches" { "public" { "buildid" "1" } }
                }
            }
        """.trimIndent()
        val verified = SteamAppInfoParser.parseAppInfo(
            413150,
            1,
            KeyValue.loadFromString(verifiedVdf)!!,
            setOf(413150),
            emptySet(),
        )!!
        assertEquals(SteamCompatTier.VERIFIED, verified.compatTier)
        assertNull("passing display=4 tests should not clutter compatNote", verified.compatNote)
        assertEquals(SteamControllerSupport.FULL, verified.controllerSupport)
        assertFalse(verified.preferDirectTouch)
        assertNull(verified.unsupportedAntiCheat)

        val heavyGpuVdf = """
            "appinfo"
            {
                "common"
                {
                    "name" "Witcher 3"
                    "type" "Game"
                    "oslist" "windows"
                    "controller_support" "partial"
                    "steam_frame_compatibility"
                    {
                        "category" "1"
                        "tests"
                        {
                            "0" { "display" "2" "token" "#SteamFrame_TestResult_UnsupportedGraphicsPerformance" }
                        }
                    }
                }
                "extended" { "absolutemousecoordinates" "1" }
                "depots"
                {
                    "292031" { "manifests" { "public" { "gid" "1" "size" "100" } } }
                    "branches" { "public" { "buildid" "1" } }
                }
            }
        """.trimIndent()
        val heavyGpu = SteamAppInfoParser.parseAppInfo(
            292030,
            1,
            KeyValue.loadFromString(heavyGpuVdf)!!,
            setOf(292030),
            emptySet(),
        )!!
        assertEquals(SteamCompatTier.UNSUPPORTED, heavyGpu.compatTier)
        assertEquals("Heavy graphics load", heavyGpu.compatNote)
        assertNull("GPU performance warning must not trigger anti-cheat block", heavyGpu.unsupportedAntiCheat)
        assertEquals(SteamControllerSupport.PARTIAL, heavyGpu.controllerSupport)
        assertTrue("absolutemousecoordinates=1 sets preferDirectTouch", heavyGpu.preferDirectTouch)

        val antiCheatVdf = """
            "appinfo"
            {
                "common"
                {
                    "name" "AC Shooter"
                    "type" "Game"
                    "oslist" "windows"
                    "steam_frame_compatibility"
                    {
                        "category" "1"
                        "tests"
                        {
                            "0" { "display" "2" "token" "#SteamFrame_TestResult_UnsupportedAntiCheatConfiguration" }
                        }
                    }
                }
                "depots"
                {
                    "999001" { "manifests" { "public" { "gid" "1" "size" "100" } } }
                    "branches" { "public" { "buildid" "1" } }
                }
            }
        """.trimIndent()
        val ac = SteamAppInfoParser.parseAppInfo(
            999000,
            1,
            KeyValue.loadFromString(antiCheatVdf)!!,
            setOf(999000),
            emptySet(),
        )!!
        assertEquals(SteamCompatTier.UNSUPPORTED, ac.compatTier)
        assertEquals("Anti-Cheat", ac.unsupportedAntiCheat)
        assertEquals(SteamControllerSupport.NONE, ac.controllerSupport)
        assertTrue("mouse-only games prefer direct touch", ac.preferDirectTouch)
    }
}
