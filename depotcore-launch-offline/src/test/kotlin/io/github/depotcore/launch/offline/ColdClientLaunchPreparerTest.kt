package io.github.depotcore.launch.offline

import com.sun.net.httpserver.HttpServer
import io.github.depotcore.core.SteamBinaryArch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest

class ColdClientLaunchPreparerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `bundled JSON manifest parses cleanly and satisfies validation`() {
        val asset = File("src/main/assets/${OfflineRuntimeManifest.DEFAULT_ASSET_PATH}")
        assertTrue("Expected bundled manifest at ${asset.absolutePath}", asset.isFile)

        val manifest = OfflineRuntimeManifest.parse(asset.readText(Charsets.UTF_8))
        assertEquals(1, manifest.schemaVersion)
        assertEquals("coldclient", manifest.coldClient.dirName)
        assertEquals("steamclient_loader_x64.exe", manifest.coldClient.loaderExeRel)
        assertEquals("steamclient_loader_x86.exe", manifest.coldClient.loaderExe32Rel)
        assertEquals("extra_dlls", manifest.coldClient.extraDllsDirRel)
        assertEquals("steamclient_loader_x64.exe", manifest.coldClient.loaderExeRelFor(SteamBinaryArch.X64))
        assertEquals("steamclient_loader_x86.exe", manifest.coldClient.loaderExeRelFor(SteamBinaryArch.X86))
        assertTrue(manifest.coldClient.urls.isNotEmpty())
        assertTrue(manifest.coldClient.requiredFiles.contains("steamclient_loader_x86.exe"))
        assertTrue(manifest.coldClient.requiredFiles.contains("steamclient.dll"))
        assertTrue(manifest.coldClient.requiredFiles.contains("extra_dlls/steamclient_extra_x86.dll"))
        assertTrue(manifest.coldClient.files.contains("steamclient_loader_x64.exe"))
        assertTrue(manifest.coldClient.files.contains("steamclient64.dll"))
    }

    @Test
    fun `buildColdClientIni and buildGbeUserIni emit expected sections and keep unlock_all disabled`() {
        val ini = ColdClientLaunchPreparer.buildColdClientIni(
            appId = 588430,
            exeDosPath = """Z:\games\588430\FalloutShelter.exe""",
            runDirDosPath = """Z:\games\588430""",
            dllsToInjectFolder = "extra_dlls",
        )
        assertTrue(ini.contains("Exe=Z:\\games\\588430\\FalloutShelter.exe"))
        assertTrue(ini.contains("AppId=588430"))
        assertTrue(ini.contains("ForceInjectSteamClient=0"))
        assertTrue(ini.contains("DllsToInjectFolder=extra_dlls"))

        val plainIni = ColdClientLaunchPreparer.buildColdClientIni(
            appId = 588430,
            exeDosPath = """Z:\games\588430\FalloutShelter.exe""",
            runDirDosPath = """Z:\games\588430""",
        )
        assertTrue(plainIni.contains("DllsToInjectFolder=\n"))

        val userIni = ColdClientLaunchPreparer.buildGbeUserIni("Alex\nBob", 76561198012345678L, "schinese")
        assertTrue(userIni.contains("account_name=Alex Bob"))
        assertTrue(userIni.contains("account_steamid=76561198012345678"))
        assertTrue(userIni.contains("language=schinese"))

        assertEquals("[app::dlcs]\nunlock_all=0\n", ColdClientLaunchPreparer.buildGbeAppIni())
        assertEquals(
            "[app::dlcs]\nunlock_all=0\n1001=DLC 1001\n2002=Soundtrack Pack\n",
            ColdClientLaunchPreparer.buildGbeAppIni(
                mapOf(
                    2002 to "Soundtrack\nPack",
                    1001 to "   ",
                    0 to "Ignored",
                    -5 to "IgnoredNeg",
                ),
            ),
        )
    }

    @Test
    fun `OfflineSteamIdentity validates parses converts and generates SteamID64`() {
        assertTrue(OfflineSteamIdentity.isValidSteamId64(OfflineSteamIdentity.DEFAULT_OFFLINE_STEAM_ID))
        assertEquals(22202L, OfflineSteamIdentity.toSteam3AccountId(OfflineSteamIdentity.DEFAULT_OFFLINE_STEAM_ID))
        assertEquals(76561198012345678L, OfflineSteamIdentity.parseSteamId64(" 76561198012345678 "))
        assertEquals(null, OfflineSteamIdentity.parseSteamId64(""))
        assertEquals(null, OfflineSteamIdentity.parseSteamId64("12345"))
        assertEquals(null, OfflineSteamIdentity.parseSteamId64("76561197960265728"))
        assertEquals(null, OfflineSteamIdentity.parseSteamId64("7656119801234567a"))
        assertEquals("Alex Bob", OfflineSteamIdentity.sanitizeAccountName("  Alex\nBob\u0000  "))
        assertEquals(null, OfflineSteamIdentity.sanitizeAccountName("   \r\n "))

        val generated = OfflineSteamIdentity.randomOfflineSteamId64()
        assertTrue(OfflineSteamIdentity.isValidSteamId64(generated))
        assertTrue(OfflineSteamIdentity.toSteam3AccountId(generated) >= 100_000_000L)
    }

    @Test
    fun `downloadFromMirrors falls back past bad HTTP and bad SHA256 mirrors`() {
        val goodPayload = "verified-coldclient-archive-payload".toByteArray(Charsets.UTF_8)
        val goodSha = sha256(goodPayload)
        val badPayload = "tampered-archive-payload".toByteArray(Charsets.UTF_8)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/bad-status") { ex ->
            ex.sendResponseHeaders(503, -1)
            ex.close()
        }
        server.createContext("/bad-hash") { ex ->
            ex.sendResponseHeaders(200, badPayload.size.toLong())
            ex.responseBody.use { it.write(badPayload) }
        }
        server.createContext("/good") { ex ->
            ex.sendResponseHeaders(200, goodPayload.size.toLong())
            ex.responseBody.use { it.write(goodPayload) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val dest = File(tmp.newFolder("dl"), "pack.7z")

            ColdClientProvisioner.downloadFromMirrors(
                urls = listOf("$base/bad-status", "$base/bad-hash", "$base/good"),
                dest = dest,
                expectedSha256 = goodSha,
            )
            assertArrayEquals(goodPayload, dest.readBytes())

            val badDest = File(tmp.newFolder("dl-fail"), "pack.7z")
            try {
                ColdClientProvisioner.downloadFromMirrors(
                    urls = listOf("$base/bad-hash"),
                    dest = badDest,
                    expectedSha256 = goodSha,
                )
                fail("Expected SHA-256 mismatch IOException")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("SHA-256 mismatch"))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `SevenZExtractor decodes real gbe_fork BCJ2 solid 7z byte-identically when present`() {
        val archive = File("/tmp/gbe-vs22.7z")
        org.junit.Assume.assumeTrue("Local gbe_fork 7z fixture not staged at /tmp/gbe-vs22.7z", archive.isFile)

        val expectedHashes = mapOf(
            "steamclient.dll" to "64ce34be1c3ec008b6f661f7dc8e17ba7963cfa38e9a6b763ddf2b48e7cc4345",
            "steamclient64.dll" to "319051c75609187f6d320b3df2d0da4eadbed72b4188144ff06fe6eff30a90d3",
            "steamclient_loader_x64.exe" to "0c89b372ab57dd8c97480d22f2727d832daf59230472a1e5520c1b61c4371be1",
            "steamclient_loader_x86.exe" to "093c6968a7f93e552af41b2a456032dc4d62ed8cb2398cbcbef2dad2ff3cfa63",
            "GameOverlayRenderer.dll" to
                "1d5774dc5e77f504babee197fece9eb36d913575fd77a29f7dfdc589f8ca65ab",
            "GameOverlayRenderer64.dll" to
                "2348ed930ab3b1bdc924103a41659e7a2acd61e8960d33719144db34d5538a75",
            "extra_dlls/steamclient_extra_x64.dll" to
                "b2cea3ff6a524463733d15bc3ab14cc4988dd1d0c972d8c6093912fd8ac56ac0",
            "extra_dlls/steamclient_extra_x86.dll" to
                "13910b9cfb79f17399bf9a1baa88f09aebc7e63386301faffe69648b93f4f561",
        )
        val prefix = "release/steamclient_experimental/"
        val actualHashes = LinkedHashMap<String, String>()
        val count = SevenZExtractor.extractMatching(
            archiveFile = archive,
            predicate = { it.startsWith(prefix) && it.removePrefix(prefix) in expectedHashes.keys },
            onEntry = { normalized, stream, _ ->
                actualHashes[normalized.removePrefix(prefix)] = sha256(stream.readBytes())
            },
        )
        assertEquals(expectedHashes.size, count)
        assertEquals(expectedHashes, actualHashes)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
