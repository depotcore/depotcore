package io.github.depotcore.launch.offline

import com.sun.net.httpserver.HttpServer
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
        assertTrue(manifest.coldClient.urls.isNotEmpty())
        assertTrue(manifest.coldClient.files.contains("steamclient_loader_x64.exe"))
        assertTrue(manifest.coldClient.files.contains("steamclient64.dll"))
    }

    @Test
    fun `buildColdClientIni and buildGbeUserIni emit expected sections and keep unlock_all disabled`() {
        val ini = ColdClientLaunchPreparer.buildColdClientIni(
            appId = 588430,
            exeDosPath = """Z:\games\588430\FalloutShelter.exe""",
            runDirDosPath = """Z:\games\588430""",
        )
        assertTrue(ini.contains("Exe=Z:\\games\\588430\\FalloutShelter.exe"))
        assertTrue(ini.contains("AppId=588430"))
        assertTrue(ini.contains("ForceInjectSteamClient=0"))

        val userIni = ColdClientLaunchPreparer.buildGbeUserIni("Alex\nBob", 76561198012345678L, "schinese")
        assertTrue(userIni.contains("account_name=Alex Bob"))
        assertTrue(userIni.contains("account_steamid=76561198012345678"))
        assertTrue(userIni.contains("language=schinese"))

        assertEquals("[app::dlcs]\nunlock_all=0\n", ColdClientLaunchPreparer.buildGbeAppIni())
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

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
