package io.github.depotcore.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamCloudSyncTest {
    private val steamId64 = 76561199102709678L // Steam3 = 1142443950
    private val steam3 = 1142443950L

    private fun mapper(
        rules: List<SteamSaveFileRule> = listOf(
            SteamSaveFileRule(
                root = "WinAppDataLocalLow",
                path = "Studio/{64BitSteamID}/Saves",
                pattern = "*.sav",
                recursive = true,
            ),
            SteamSaveFileRule(
                root = "WinMyDocuments",
                path = "MyGame",
                pattern = "*",
                recursive = false,
            ),
        ),
        remoteDir: String? = "appdata_roaming/GSE Saves/100/remote",
    ): SteamCloudPathMapper = SteamCloudPathMapper(
        steamId64 = steamId64,
        saveRules = rules,
        remoteStorageBrokerDir = remoteDir,
    )

    @Test
    fun `maps Auto-Cloud prefixes, placeholders, and ISteamRemoteStorage paths both ways`() {
        val m = mapper()
        // Valve format without slash after %...% and with slash after %...%
        assertEquals(
            "appdata_locallow/Studio/$steamId64/Saves/slot1.sav",
            m.cloudPathToBrokerPath("%WinAppDataLocalLow%Studio/{64BitSteamID}/Saves/slot1.sav"),
        )
        assertEquals(
            "documents/MyGame/config.ini",
            m.cloudPathToBrokerPath("%WinMyDocuments%/MyGame\\config.ini"),
        )
        assertEquals(
            "appdata_roaming/GSE Saves/100/remote/sub/profile.bin",
            m.cloudPathToBrokerPath("sub/profile.bin"),
        )
        // Unsafe traversal rejected
        assertNull(m.cloudPathToBrokerPath("%WinMyDocuments%../escape.txt"))
        assertNull(m.cloudPathToBrokerPath("../escape.txt"))
        assertNull(m.cloudPathToBrokerPath("%UnknownRoot%save.dat"))

        // Scan rules expand {64BitSteamID} and include remote storage
        assertEquals(3, m.scanRules.size)
        assertEquals("appdata_locallow/Studio/$steamId64/Saves", m.scanRules[0].brokerScanDir)
        assertEquals(
            "%WinAppDataLocalLow%Studio/$steamId64/Saves/slot1.sav",
            m.brokerPathToCloudPath("appdata_locallow/Studio/$steamId64/Saves/slot1.sav", m.scanRules[0]),
        )
        assertEquals(
            "sub/profile.bin",
            m.brokerPathToCloudPath("appdata_roaming/GSE Saves/100/remote/sub/profile.bin", m.scanRules[2]),
        )

        // Direct mode leaves root=0 unmapped
        val direct = mapper(remoteDir = null)
        assertNull(direct.cloudPathToBrokerPath("profile.bin"))
        assertTrue(
            SteamCloudPathMapper.combineChangelistPath("%WinMyDocuments%", "MyGame/a.sav") ==
                "%WinMyDocuments%MyGame/a.sav",
        )
        assertTrue(m.matchesPattern("SLOT1.SAV", "*.sav"))
        assertFalse(m.matchesPattern("notes.txt", "*.sav"))
    }

    @Test
    fun `first sync downloads into empty local, skips upload wipe, and flags conflict when both non-empty`() {
        val m = mapper()
        val rf = CloudRemoteFile(
            cloudPath = "%WinMyDocuments%MyGame/save.dat",
            sha1Hex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            rawSize = 100,
            timestampSec = 2000,
            persistState = CloudStoragePersistState.PERSISTED,
            machineName = "DESKTOP-PC",
        )
        val remote = CloudRemoteChangelist(appId = 100, currentChangeNumber = 5, files = listOf(rf))

        // Empty local + remote non-empty -> DOWNLOAD pulls cleanly
        val pull = CloudSyncPlanner.plan(null, emptyList(), remote, m, CloudSyncDirection.DOWNLOAD)
        assertEquals(CloudPlanStatus.EXECUTE, pull.status)
        assertEquals(1, pull.downloads.size)
        assertEquals("documents/MyGame/save.dat", pull.downloads.single().brokerRelPath)

        // Empty local + remote non-empty + no baseline -> UPLOAD must NOT delete remote!
        val safeUpload = CloudSyncPlanner.plan(null, emptyList(), remote, m, CloudSyncDirection.UPLOAD)
        assertEquals(CloudPlanStatus.CONFLICT, safeUpload.status)

        // Non-empty different local + remote non-empty -> CONFLICT
        val localDiff = CloudLocalFile(
            cloudPath = "%WinMyDocuments%MyGame/save.dat",
            brokerRelPath = "documents/MyGame/save.dat",
            sha1Hex = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            size = 120,
            mtimeMs = 3000_000L,
        )
        val conflict = CloudSyncPlanner.plan(null, listOf(localDiff), remote, m, CloudSyncDirection.DOWNLOAD)
        assertEquals(CloudPlanStatus.CONFLICT, conflict.status)
        assertEquals("DESKTOP-PC", conflict.remoteSummary?.deviceName)
        assertEquals(1, conflict.conflicts.size)

        // Identical SHA-1 on first sync -> UP_TO_DATE and establish baseline
        val localSame = localDiff.copy(sha1Hex = rf.sha1Hex)
        val converged = CloudSyncPlanner.plan(null, listOf(localSame), remote, m, CloudSyncDirection.DOWNLOAD)
        assertEquals(CloudPlanStatus.UP_TO_DATE, converged.status)
        assertTrue(converged.establishBaselineOnly)
    }

    @Test
    fun `three-way planner handles remote update, local update, deletion tombstone, divergence, and resolutions`() {
        val m = mapper()
        val key = "%WinMyDocuments%MyGame/save.dat"
        val base = CloudSyncState(
            appId = 100,
            steamId64 = steamId64,
            lastChangeNumber = 10,
            entries = mapOf(
                SteamCloudPathMapper.normalizeKey(key) to CloudTrackedEntry(
                    cloudPath = key,
                    brokerRelPath = "documents/MyGame/save.dat",
                    sha1Hex = "1111111111111111111111111111111111111111",
                    size = 50,
                    mtimeMs = 1000_000L,
                    remoteTimestampSec = 1000,
                ),
            ),
        )
        val localBase =
            CloudLocalFile(key, "documents/MyGame/save.dat", "1111111111111111111111111111111111111111", 50, 1000_000L)
        val localEdited = localBase.copy(
            sha1Hex = "2222222222222222222222222222222222222222",
            size = 60,
            mtimeMs = 2000_000L,
        )
        val remoteBase =
            CloudRemoteFile(
                key,
                "1111111111111111111111111111111111111111",
                50,
                1000,
                CloudStoragePersistState.PERSISTED,
            )
        val remoteEdited = remoteBase.copy(
            sha1Hex = "3333333333333333333333333333333333333333",
            rawSize = 70,
            timestampSec = 2500,
        )

        // 1. Only local edited -> UPLOAD pushes; DOWNLOAD keeps local
        val uploadPlan = CloudSyncPlanner.plan(
            base,
            listOf(localEdited),
            CloudRemoteChangelist(100, 10, listOf(remoteBase)),
            m,
            CloudSyncDirection.UPLOAD,
        )
        assertEquals(CloudPlanStatus.EXECUTE, uploadPlan.status)
        assertEquals(1, uploadPlan.uploads.size)
        val dlWithPending = CloudSyncPlanner.plan(
            base.copy(pendingUpload = true),
            listOf(localEdited),
            CloudRemoteChangelist(100, 10, listOf(remoteBase)),
            m,
            CloudSyncDirection.DOWNLOAD,
        )
        assertEquals(CloudPlanStatus.EXECUTE, dlWithPending.status)
        assertEquals(1, dlWithPending.uploads.size)

        // 2. Local explicitly deleted tracked file -> UPLOAD emits remoteDelete
        val delPlan = CloudSyncPlanner.plan(
            base,
            emptyList(),
            CloudRemoteChangelist(100, 10, listOf(remoteBase)),
            m,
            CloudSyncDirection.UPLOAD,
        )
        assertEquals(CloudPlanStatus.EXECUTE, delPlan.status)
        assertEquals(listOf(key), delPlan.remoteDeletes)

        // 3. Only remote updated -> DOWNLOAD pulls
        val pullPlan = CloudSyncPlanner.plan(
            base,
            listOf(localBase),
            CloudRemoteChangelist(100, 11, listOf(remoteEdited)),
            m,
            CloudSyncDirection.DOWNLOAD,
        )
        assertEquals(CloudPlanStatus.EXECUTE, pullPlan.status)
        assertEquals(1, pullPlan.downloads.size)

        // 4. Both edited -> CONFLICT, then KEEP_LOCAL / KEEP_REMOTE resolve cleanly
        val conflict = CloudSyncPlanner.plan(
            base,
            listOf(localEdited),
            CloudRemoteChangelist(100, 11, listOf(remoteEdited)),
            m,
            CloudSyncDirection.DOWNLOAD,
        )
        assertEquals(CloudPlanStatus.CONFLICT, conflict.status)

        val keepLocal = CloudSyncPlanner.plan(
            base,
            listOf(localEdited),
            CloudRemoteChangelist(100, 11, listOf(remoteEdited)),
            m,
            CloudSyncDirection.DOWNLOAD,
            CloudSyncResolution.KEEP_LOCAL,
        )
        assertEquals(CloudPlanStatus.EXECUTE, keepLocal.status)
        assertEquals(1, keepLocal.uploads.size)

        val keepRemote = CloudSyncPlanner.plan(
            base,
            listOf(localEdited),
            CloudRemoteChangelist(100, 11, listOf(remoteEdited)),
            m,
            CloudSyncDirection.DOWNLOAD,
            CloudSyncResolution.KEEP_REMOTE,
        )
        assertEquals(CloudPlanStatus.EXECUTE, keepRemote.status)
        assertEquals(1, keepRemote.downloads.size)
    }
}
