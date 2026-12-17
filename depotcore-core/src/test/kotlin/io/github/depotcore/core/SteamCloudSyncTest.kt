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

        // 2. Partial deliberate local delete (1 of 2 tracked files) -> UPLOAD emits remoteDelete for the removed file.
        val key2 = "%WinMyDocuments%MyGame/slot2.dat"
        val twoFileBase = base.copy(
            entries = base.entries + (
                SteamCloudPathMapper.normalizeKey(key2) to CloudTrackedEntry(
                    cloudPath = key2,
                    brokerRelPath = "documents/MyGame/slot2.dat",
                    sha1Hex = "4444444444444444444444444444444444444444",
                    size = 80,
                    mtimeMs = 1000_000L,
                    remoteTimestampSec = 1000,
                )
                ),
        )
        val remoteSlot2 = CloudRemoteFile(
            key2,
            "4444444444444444444444444444444444444444",
            80,
            1000,
            CloudStoragePersistState.PERSISTED,
        )
        val partialDelPlan = CloudSyncPlanner.plan(
            twoFileBase,
            listOf(localBase),
            CloudRemoteChangelist(100, 10, listOf(remoteBase, remoteSlot2)),
            m,
            CloudSyncDirection.UPLOAD,
        )
        assertEquals(CloudPlanStatus.EXECUTE, partialDelPlan.status)
        assertTrue(partialDelPlan.uploads.isEmpty())
        assertEquals(listOf(key2), partialDelPlan.remoteDeletes)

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

    @Test
    fun `empty local with non-empty baseline never wipes cloud and restores safely on reinstall`() {
        val m = mapper()
        val key1 = "%WinMyDocuments%MyGame/slot1.sav"
        val key2 = "%WinMyDocuments%MyGame/slot2.sav"
        val sha1 = "1111111111111111111111111111111111111111"
        val sha2 = "2222222222222222222222222222222222222222"
        val base = CloudSyncState(
            appId = 100,
            steamId64 = steamId64,
            lastChangeNumber = 10,
            entries = mapOf(
                SteamCloudPathMapper.normalizeKey(key1) to CloudTrackedEntry(
                    cloudPath = key1,
                    brokerRelPath = "documents/MyGame/slot1.sav",
                    sha1Hex = sha1,
                    size = 50,
                    mtimeMs = 1000_000L,
                    remoteTimestampSec = 1000,
                ),
                SteamCloudPathMapper.normalizeKey(key2) to CloudTrackedEntry(
                    cloudPath = key2,
                    brokerRelPath = "documents/MyGame/slot2.sav",
                    sha1Hex = sha2,
                    size = 60,
                    mtimeMs = 1000_000L,
                    remoteTimestampSec = 1000,
                ),
            ),
        )
        val remoteSame = CloudRemoteChangelist(
            appId = 100,
            currentChangeNumber = 10,
            files = listOf(
                CloudRemoteFile(key1, sha1, 50, 1000, CloudStoragePersistState.PERSISTED),
                CloudRemoteFile(key2, sha2, 60, 1000, CloudStoragePersistState.PERSISTED),
            ),
        )
        val remoteNewer = CloudRemoteChangelist(
            appId = 100,
            currentChangeNumber = 12,
            files = listOf(
                CloudRemoteFile(
                    key1,
                    "3333333333333333333333333333333333333333",
                    70,
                    2000,
                    CloudStoragePersistState.PERSISTED,
                ),
                CloudRemoteFile(key2, sha2, 60, 1000, CloudStoragePersistState.PERSISTED),
            ),
        )

        // UPLOAD with empty local + old baseline MUST escalate to CONFLICT with zero remoteDeletes.
        val uploadPlan = CloudSyncPlanner.plan(base, emptyList(), remoteSame, m, CloudSyncDirection.UPLOAD)
        assertEquals(CloudPlanStatus.CONFLICT, uploadPlan.status)
        assertTrue(uploadPlan.remoteDeletes.isEmpty())
        assertEquals(0, uploadPlan.localSummary?.fileCount)
        assertEquals(2, uploadPlan.remoteSummary?.fileCount)

        // MANUAL with empty local + old baseline MUST escalate to CONFLICT with zero remoteDeletes.
        val manualPlan = CloudSyncPlanner.plan(base, emptyList(), remoteSame, m, CloudSyncDirection.MANUAL)
        assertEquals(CloudPlanStatus.CONFLICT, manualPlan.status)
        assertTrue(manualPlan.remoteDeletes.isEmpty())

        // DOWNLOAD with pendingUpload=true + empty local MUST escalate to CONFLICT (never flush remoteDeletes!).
        val pendingDl = CloudSyncPlanner.plan(
            base.copy(pendingUpload = true),
            emptyList(),
            remoteSame,
            m,
            CloudSyncDirection.DOWNLOAD,
        )
        assertEquals(CloudPlanStatus.CONFLICT, pendingDl.status)
        assertTrue(pendingDl.remoteDeletes.isEmpty())

        // DOWNLOAD with pendingUpload=false + empty local (reinstall / fresh prefix) pulls remote saves
        // instead of silently returning UP_TO_DATE and leaving the user with empty saves.
        val reinstallDl = CloudSyncPlanner.plan(base, emptyList(), remoteSame, m, CloudSyncDirection.DOWNLOAD)
        assertEquals(CloudPlanStatus.EXECUTE, reinstallDl.status)
        assertEquals(2, reinstallDl.downloads.size)
        assertTrue(reinstallDl.remoteDeletes.isEmpty())

        val reinstallNewerDl = CloudSyncPlanner.plan(base, emptyList(), remoteNewer, m, CloudSyncDirection.DOWNLOAD)
        assertEquals(CloudPlanStatus.EXECUTE, reinstallNewerDl.status)
        assertEquals(2, reinstallNewerDl.downloads.size)
        assertTrue(reinstallNewerDl.remoteDeletes.isEmpty())

        // Explicit user conflict resolution still works as intended.
        val explicitWipe = CloudSyncPlanner.plan(
            base,
            emptyList(),
            remoteSame,
            m,
            CloudSyncDirection.UPLOAD,
            CloudSyncResolution.KEEP_LOCAL,
        )
        assertEquals(CloudPlanStatus.EXECUTE, explicitWipe.status)
        assertEquals(listOf(key1, key2), explicitWipe.remoteDeletes)

        val explicitRestore = CloudSyncPlanner.plan(
            base,
            emptyList(),
            remoteSame,
            m,
            CloudSyncDirection.UPLOAD,
            CloudSyncResolution.KEEP_REMOTE,
        )
        assertEquals(CloudPlanStatus.EXECUTE, explicitRestore.status)
        assertEquals(2, explicitRestore.downloads.size)
    }

    @Test
    fun `matches star-dot-star wildcard and sibling companion extensions`() {
        val m = mapper(
            rules = listOf(
                SteamSaveFileRule(
                    root = "gameinstall",
                    path = "portal/SAVE",
                    pattern = "*.sav",
                    recursive = false,
                    siblings = listOf("tga", ".TXT"),
                ),
            ),
            remoteDir = null,
        )
        // Windows *.* matches both files with extensions and extensionless files.
        assertTrue(m.matchesPattern("autosave.sav", "*.*"))
        assertTrue(m.matchesPattern("SETTINGS", "*.*"))

        val rule = m.scanRules.single()
        assertEquals(listOf("tga", "txt"), rule.siblings)
        assertTrue(m.matchesAnyScanRule("game/portal/SAVE/autosave.sav"))
        assertTrue(m.matchesAnyScanRule("game/portal/SAVE/autosave.tga"))
        assertTrue(m.matchesAnyScanRule("game/portal/SAVE/autosave.TXT"))
        assertFalse(m.matchesAnyScanRule("game/portal/SAVE/autosave.png"))

        val stems = setOf(SteamCloudPathMapper.fileStemLower("autosave.sav"))
        assertTrue(m.isSiblingOf("autosave.TGA", stems, rule))
        assertTrue(m.isSiblingOf("autosave.txt", stems, rule))
        assertFalse(m.isSiblingOf("stray.tga", stems, rule))
        assertFalse(m.isSiblingOf("autosave.png", stems, rule))
    }

    @Test
    fun `normalizeKey canonicalizes root aliases, SteamID placeholders, and path segments`() {
        val m = mapper()
        // Root aliases collapse to the same key as canonical roots.
        assertEquals(m.normalizeKey("%WinMyDocuments%MyGame/save.dat"), m.normalizeKey("%MyDocuments%MyGame/save.dat"))
        assertEquals(
            m.normalizeKey("%WinAppDataLocalLow%Studio/save.sav"),
            m.normalizeKey("%WinAppDataLLocalLow%Studio/save.sav"),
        )
        assertEquals(
            m.normalizeKey("%WinAppDataLocalLow%Studio/save.sav"),
            m.normalizeKey("%AppDataLocalLow%/Studio//./save.sav"),
        )
        assertEquals(m.normalizeKey("%WinAppDataLocal%a/b"), m.normalizeKey("%AppDataLocal%a\\b"))
        assertEquals(m.normalizeKey("%WinAppDataRoaming%a/b"), m.normalizeKey("%AppDataRoaming%a/b"))
        assertEquals(m.normalizeKey("%WinSavedGames%a/b"), m.normalizeKey("%SavedGames%a/b"))
        assertEquals(m.normalizeKey("%WinPublicDocuments%a/b"), m.normalizeKey("%PublicDocuments%a/b"))
        assertEquals(m.normalizeKey("sub/profile.bin"), m.normalizeKey("/sub//./profile.bin"))

        // SteamID64 / Steam3AccountID placeholders match expanded numeric local paths regardless of case.
        assertEquals(
            m.normalizeKey("%WinAppDataLocalLow%Studio/$steamId64/Saves/slot1.sav"),
            m.normalizeKey("%WinAppDataLocalLow%Studio/{64BitSteamID}/Saves/slot1.sav"),
        )
        assertEquals(
            m.normalizeKey("%WinAppDataLocalLow%Studio/$steamId64/Saves/slot1.sav"),
            m.normalizeKey("%WinAppDataLLocalLow%Studio/{64bitsteamid}/Saves/slot1.sav"),
        )
        assertEquals(
            m.normalizeKey("%WinMyDocuments%MyGame/$steam3/save.dat"),
            m.normalizeKey("%MyDocuments%MyGame/{Steam3AccountID}/save.dat"),
        )
    }

    @Test
    fun `alias root and SteamID placeholder never schedule simultaneous download and local delete`() {
        val m = mapper()
        val shaV1 = "1111111111111111111111111111111111111111"
        val shaV2 = "2222222222222222222222222222222222222222"
        val remoteAlias = "%MyDocuments%MyGame/save.dat"
        val localCanonical = "%WinMyDocuments%MyGame/save.dat"
        val remotePlaceholder = "%WinAppDataLLocalLow%Studio/{64BitSteamID}/Saves/slot1.sav"
        val localExpanded = "%WinAppDataLocalLow%Studio/$steamId64/Saves/slot1.sav"

        val localFiles = listOf(
            CloudLocalFile(localCanonical, "documents/MyGame/save.dat", shaV1, 100, 1000_000L),
            CloudLocalFile(localExpanded, "appdata_locallow/Studio/$steamId64/Saves/slot1.sav", shaV1, 200, 1000_000L),
        )
        val base = CloudSyncState(
            appId = 100,
            steamId64 = steamId64,
            lastChangeNumber = 10,
            entries = mapOf(
                m.normalizeKey(localCanonical) to CloudTrackedEntry(
                    localCanonical,
                    "documents/MyGame/save.dat",
                    shaV1,
                    100,
                    1000_000L,
                    1000,
                ),
                m.normalizeKey(localExpanded) to CloudTrackedEntry(
                    localExpanded,
                    "appdata_locallow/Studio/$steamId64/Saves/slot1.sav",
                    shaV1,
                    200,
                    1000_000L,
                    1000,
                ),
            ),
        )
        val remoteSame = CloudRemoteChangelist(
            appId = 100,
            currentChangeNumber = 10,
            files = listOf(
                CloudRemoteFile(remoteAlias, shaV1, 100, 1000, CloudStoragePersistState.PERSISTED),
                CloudRemoteFile(remotePlaceholder, shaV1, 200, 1000, CloudStoragePersistState.PERSISTED),
            ),
        )

        // Identical files under alias/placeholder must be UP_TO_DATE (not EXECUTE or CONFLICT).
        val upToDate = CloudSyncPlanner.plan(base, localFiles, remoteSame, m, CloudSyncDirection.DOWNLOAD)
        assertEquals(CloudPlanStatus.UP_TO_DATE, upToDate.status)

        // Remote update must download both and emit ZERO localDeletes.
        val remoteUpdated = CloudRemoteChangelist(
            appId = 100,
            currentChangeNumber = 11,
            files = listOf(
                CloudRemoteFile(remoteAlias, shaV2, 120, 2000, CloudStoragePersistState.PERSISTED),
                CloudRemoteFile(remotePlaceholder, shaV2, 220, 2000, CloudStoragePersistState.PERSISTED),
            ),
        )
        val pullPlan = CloudSyncPlanner.plan(base, localFiles, remoteUpdated, m, CloudSyncDirection.DOWNLOAD)
        assertEquals(CloudPlanStatus.EXECUTE, pullPlan.status)
        assertEquals(2, pullPlan.downloads.size)
        assertTrue("Updated alias/placeholder files must never be locally deleted", pullPlan.localDeletes.isEmpty())

        // Explicit KEEP_REMOTE must also emit ZERO localDeletes.
        val keepRemote = CloudSyncPlanner.plan(
            base,
            localFiles,
            remoteUpdated,
            m,
            CloudSyncDirection.DOWNLOAD,
            CloudSyncResolution.KEEP_REMOTE,
        )
        assertEquals(CloudPlanStatus.EXECUTE, keepRemote.status)
        assertEquals(2, keepRemote.downloads.size)
        assertTrue(keepRemote.localDeletes.isEmpty())

        // Local edit uploaded back to Valve must reuse remote's original cloudPath spelling and emit ZERO remoteDeletes.
        val localEdited = localFiles.map { it.copy(sha1Hex = shaV2, size = it.size + 10) }
        val pushPlan = CloudSyncPlanner.plan(base, localEdited, remoteSame, m, CloudSyncDirection.UPLOAD)
        assertEquals(CloudPlanStatus.EXECUTE, pushPlan.status)
        assertEquals(setOf(remoteAlias, remotePlaceholder), pushPlan.uploads.map { it.cloudPath }.toSet())
        assertTrue(pushPlan.remoteDeletes.isEmpty())
    }
}
