package io.github.depotcore.amphora

import io.github.depotcore.launch.offline.ColdClientLaunchPreparer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SteamLaunchPreparerTest {
    @Test
    fun `encodeMdockAuth writes exact MDOCK001 little-endian header and payload`() {
        val steamId = 76561198012345678L
        val appId = 588430
        val account = "testuser"
        val token = "eyJhbGciOiJFZERTQSJ9.eyJzdWIiOiI3NjU2MTE5ODAxMjM0NTY3OCJ9.sig_123-abc"
        val bytes = SteamLaunchPreparer.encodeMdockAuth(steamId, appId, account, token)

        assertEquals(24 + account.length + token.length, bytes.size)
        assertEquals("MDOCK001", String(bytes, 0, 8, Charsets.US_ASCII))
        val bb = ByteBuffer.wrap(bytes, 8, 16).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(steamId, bb.long)
        assertEquals(appId, bb.int)
        assertEquals(account.length, bb.short.toInt() and 0xFFFF)
        assertEquals(token.length, bb.short.toInt() and 0xFFFF)
        assertEquals(account, String(bytes, 24, account.length, Charsets.US_ASCII))
        assertEquals(token, String(bytes, 24 + account.length, token.length, Charsets.US_ASCII))
    }

    @Test
    fun `buildAppManifestAcf encodes buildid, StateFlags=4 and installed depots`() {
        val acf = SteamLaunchPreparer.buildAppManifestAcf(
            appId = 588430,
            gameName = "Fallout Shelter",
            installDir = "588430",
            buildToken = "b:25639016;588431:3728416975799074482,588432:5619219009071264452",
            lastOwnerSteamId = 76561198012345678L,
            language = "schinese",
        )
        assertTrue(acf.contains("\"appid\"\t\t\"588430\""))
        assertTrue(acf.contains("\"StateFlags\"\t\t\"4\""))
        assertTrue(acf.contains("\"buildid\"\t\t\"25639016\""))
        assertTrue(acf.contains("\"588431\""))
        assertTrue(acf.contains("\"3728416975799074482\""))
        assertTrue(acf.contains("\"588432\""))
        assertTrue(acf.contains("\"language\"\t\t\"schinese\""))
    }

    @Test
    fun `buildLibraryFoldersVdf escapes backslashes and registers session app`() {
        val vdf = SteamLaunchPreparer.buildLibraryFoldersVdf(
            primaryRootDos = """Z:\data\runtime\valve-steam""",
            sessionLibraryDos = """Z:\cache\sessions\s1\library""",
            appId = 588430,
        )
        assertTrue(vdf.contains(""""path"		"Z:\\data\\runtime\\valve-steam""""))
        assertTrue(vdf.contains(""""path"		"Z:\\cache\\sessions\\s1\\library""""))
        assertTrue(vdf.contains(""""588430"		"0""""))
    }

    @Test
    fun `bundled valve-runtime JSON parses cleanly and coldClient helper remains wired`() {
        val asset = File("src/main/assets/${ValveRuntimePack.DEFAULT_ASSET_PATH}")
        assertTrue("Expected bundled Valve manifest at ${asset.absolutePath}", asset.isFile)
        val pack = ValveRuntimePack.parse(asset.readText(Charsets.UTF_8))
        assertEquals("valve-steam", pack.dirName)
        assertTrue(pack.urls.isNotEmpty())
        assertEquals("steamclient64.dll", pack.files["steamclient64.dll"])

        val ini = ColdClientLaunchPreparer.buildColdClientIni(
            appId = 588430,
            exeDosPath = """Z:\games\588430\FalloutShelter.exe""",
            runDirDosPath = """Z:\games\588430""",
        )
        assertTrue(ini.contains("Exe=Z:\\games\\588430\\FalloutShelter.exe"))
        assertTrue(ini.contains("AppId=588430"))
        assertTrue(ini.contains("ForceInjectSteamClient=0"))
    }
}
