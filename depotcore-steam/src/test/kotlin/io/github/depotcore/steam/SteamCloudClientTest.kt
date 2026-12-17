package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.KeyValue
import io.github.depotcore.core.CloudSyncState
import io.github.depotcore.core.CloudTrackedEntry
import io.github.depotcore.core.SteamException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SteamCloudClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `SteamCloudStateStore round-trips state and isolates accounts`() {
        val store = SteamCloudStateStore(tmp.newFolder("cloud-state"))
        val state = CloudSyncState(
            appId = 1366540,
            steamId64 = 76561199102709678L,
            lastChangeNumber = 42L,
            pendingUpload = true,
            entries = mapOf(
                "%winappdatalocallow%studio/save.dsv" to CloudTrackedEntry(
                    cloudPath = "%WinAppDataLocalLow%Studio/save.dsv",
                    brokerRelPath = "appdata_locallow/Studio/save.dsv",
                    sha1Hex = "a".repeat(40),
                    size = 1024L,
                    mtimeMs = 1_700_000_000_000L,
                    remoteTimestampSec = 1_700_000_000L,
                ),
            ),
        )
        store.save(state)
        val loaded = store.load(76561199102709678L, 1366540)
        assertNotNull(loaded)
        assertEquals(42L, loaded!!.lastChangeNumber)
        assertTrue(loaded.pendingUpload)
        assertEquals(1, loaded.entries.size)
        // Different SteamID64 must NOT read another account's baseline.
        assertEquals(null, store.load(76561197960287930L, 1366540))

        // Alias root and {64BitSteamID} persisted in cloudPath are keyed canonically with expanded SteamID on load.
        val aliasState = CloudSyncState(
            appId = 1366541,
            steamId64 = 76561199102709678L,
            lastChangeNumber = 5L,
            pendingUpload = false,
            entries = mapOf(
                "raw" to CloudTrackedEntry(
                    cloudPath = "%WinAppDataLLocalLow%Studio/{64BitSteamID}/save.sav",
                    brokerRelPath = "appdata_locallow/Studio/76561199102709678/save.sav",
                    sha1Hex = "b".repeat(40),
                    size = 512L,
                    mtimeMs = 1_700_000_000_000L,
                    remoteTimestampSec = 1_700_000_000L,
                ),
            ),
        )
        store.save(aliasState)
        val loadedAlias = store.load(76561199102709678L, 1366541)!!
        assertTrue(
            "%winappdatalocallow%studio/76561199102709678/save.sav" in loadedAlias.entries,
        )
    }

    @Test
    fun `decodeDownloadedPayload handles raw, ZIP, GZIP, and rejects SHA-1 mismatch`() {
        val raw = "dyson-sphere-program-save-payload-1234567890".toByteArray(Charsets.UTF_8)
        val sha = JavaSteamCloudTransport.sha1Hex(raw)

        // Raw
        assertArrayEquals(
            raw,
            JavaSteamCloudTransport.decodeDownloadedPayload(raw, false, null, false, sha, "slot1.dsv"),
        )

        // Single-entry ZIP (desktop Steam Cloud default compression)
        val zipBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("slot1.dsv"))
                zos.write(raw)
                zos.closeEntry()
            }
        }.toByteArray()
        assertArrayEquals(
            raw,
            JavaSteamCloudTransport.decodeDownloadedPayload(zipBytes, false, null, true, sha, "slot1.dsv"),
        )

        // GZIP
        val gzipBytes = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(raw) }
        }.toByteArray()
        assertArrayEquals(
            raw,
            JavaSteamCloudTransport.decodeDownloadedPayload(gzipBytes, false, null, true, sha, "slot1.dsv"),
        )

        // Corrupt SHA-1 rejected
        assertThrows(SteamException::class.java) {
            JavaSteamCloudTransport.decodeDownloadedPayload(raw, false, null, false, "0".repeat(40), "slot1.dsv")
        }

        // Verified Valve EHTTPMethod ordinals
        assertEquals("POST", JavaSteamCloudTransport.steamHttpMethodName(3))
        assertEquals("PUT", JavaSteamCloudTransport.steamHttpMethodName(4))
    }

    @Test
    fun `SteamAppInfoParser extracts ufs quota and rootoverrides`() {
        val ufs = KeyValue("ufs").apply {
            children += KeyValue("quota", "104857600")
            children += KeyValue("maxnumfiles", "100")
            children += KeyValue("rootoverrides").apply {
                children += KeyValue("0").apply {
                    children += KeyValue("root", "WinMyDocuments")
                    children += KeyValue("os", "Windows")
                    children += KeyValue("useinstead", "WinAppDataLocal")
                    children += KeyValue("addpath", "Migrated")
                    children += KeyValue("pathtransforms").apply {
                        children += KeyValue("0").apply {
                            children += KeyValue("find", "OldDir")
                            children += KeyValue("replace", "NewDir")
                        }
                    }
                }
            }
        }
        val quota = SteamAppInfoParser.parseCloudQuota(ufs)
        assertEquals(104857600L, quota.maxBytes)
        assertEquals(100, quota.maxNumFiles)
        val overrides = SteamAppInfoParser.parseRootOverrides(ufs["rootoverrides"])
        assertEquals(1, overrides.size)
        assertEquals("WinAppDataLocal", overrides[0].useInstead)
        assertEquals("Migrated", overrides[0].addPath)
        assertEquals(listOf("OldDir" to "NewDir"), overrides[0].pathReplacements)
    }

    @Test
    fun `SteamAppInfoParser extracts ufs savefiles with siblings`() {
        val saveFiles = KeyValue("savefiles").apply {
            children += KeyValue("0").apply {
                children += KeyValue("root", "gameinstall")
                children += KeyValue("path", "portal/SAVE")
                children += KeyValue("pattern", "*.sav")
                children += KeyValue("siblings", "tga")
                children += KeyValue("platforms").apply {
                    children += KeyValue("1", "Windows")
                }
            }
            children += KeyValue("1").apply {
                children += KeyValue("root", "WinMyDocuments")
                children += KeyValue("path", "Quake4")
                children += KeyValue("pattern", "*.save")
                children += KeyValue("siblings", ".TXT; *.tga ; tga")
                children += KeyValue("recursive", "1")
            }
            children += KeyValue("2").apply {
                children += KeyValue("root", "MacDocuments")
                children += KeyValue("path", "MacOnly")
                children += KeyValue("pattern", "*.sav")
                children += KeyValue("platforms").apply {
                    children += KeyValue("1", "MacOS")
                }
            }
        }
        val parsed = SteamAppInfoParser.parseSaveFiles(saveFiles)
        assertEquals(2, parsed.size)
        assertEquals("gameinstall", parsed[0].root)
        assertEquals("portal/SAVE", parsed[0].path)
        assertEquals("*.sav", parsed[0].pattern)
        assertEquals(listOf("tga"), parsed[0].siblings)
        assertEquals(listOf("txt", "tga"), parsed[1].siblings)
        assertEquals(true, parsed[1].recursive)
    }
}
