package io.github.depotcore.amphora

import build.amphora.plugin.FileBroker
import build.amphora.plugin.FileListPage
import build.amphora.plugin.FileStat
import build.amphora.plugin.IFileBroker
import build.amphora.plugin.SyncDirection
import build.amphora.plugin.SyncRequest
import build.amphora.plugin.SyncResolution
import build.amphora.plugin.SyncStatus
import io.github.depotcore.core.CloudRemoteChangelist
import io.github.depotcore.core.CloudRemoteFile
import io.github.depotcore.core.CloudStoragePersistState
import io.github.depotcore.core.SteamArtworkUrls
import io.github.depotcore.core.SteamCloudQuota
import io.github.depotcore.core.SteamErrorCode
import io.github.depotcore.core.SteamException
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.core.SteamSaveFileRule
import io.github.depotcore.steam.CloudBatchUploadResult
import io.github.depotcore.steam.CloudUploadPayload
import io.github.depotcore.steam.CredentialVault
import io.github.depotcore.steam.JavaSteamCloudTransport
import io.github.depotcore.steam.SteamCloudStateStore
import io.github.depotcore.steam.SteamCloudTransport
import io.github.depotcore.steam.SteamCredentials
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SteamCloudSyncManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeVault(var creds: SteamCredentials?) : CredentialVault {
        override fun load(): SteamCredentials? = creds
        override fun save(credentials: SteamCredentials) {
            creds = credentials
        }
        override fun updateCellId(cellId: Int) {
            creds = creds?.copy(cellId = cellId)
        }
        override fun clear() {
            creds = null
        }
    }

    private class DirCloudSaveAccess(private val root: File) : CloudSaveAccess {
        override fun stat(relPath: String): FileStat? {
            val f = File(root, relPath)
            if (!f.exists()) return null
            return FileStat().apply {
                this.relPath = relPath
                isDir = f.isDirectory
                sizeBytes = if (isDir) 0L else f.length()
                mtimeMs = f.lastModified()
            }
        }

        override fun listAll(relPath: String): List<FileStat> {
            val dir = File(root, relPath)
            if (!dir.isDirectory) return emptyList()
            return dir.listFiles().orEmpty().sortedBy { it.name }.map { f ->
                val childRel = if (relPath.isEmpty()) f.name else "$relPath/${f.name}"
                FileStat().apply {
                    this.relPath = childRel
                    isDir = f.isDirectory
                    sizeBytes = if (isDir) 0L else f.length()
                    mtimeMs = f.lastModified()
                }
            }
        }

        override fun readBytes(relPath: String): ByteArray = File(root, relPath).readBytes()

        override fun hashAndSize(relPath: String): Pair<String, Long> {
            val bytes = readBytes(relPath)
            return JavaSteamCloudTransport.sha1Hex(bytes) to bytes.size.toLong()
        }

        override fun writeAtomically(relPath: String, data: ByteArray) {
            val f = File(root, relPath)
            f.parentFile?.mkdirs()
            f.writeBytes(data)
        }

        override fun delete(relPath: String): Boolean = File(root, relPath).delete()
    }

    private class FakeCloudTransport : SteamCloudTransport {
        var changeNumber = 10L
        val files = LinkedHashMap<String, ByteArray>()
        var failNextWith: Throwable? = null
        var lastUploadedPaths = emptyList<String>()
        var lastDeletedPaths = emptyList<String>()

        override fun getAppFileChangelist(appId: Int): CloudRemoteChangelist {
            failNextWith?.let {
                failNextWith = null
                throw it
            }
            return CloudRemoteChangelist(
                appId = appId,
                currentChangeNumber = changeNumber,
                files = files.map { (path, bytes) ->
                    CloudRemoteFile(
                        cloudPath = path,
                        sha1Hex = JavaSteamCloudTransport.sha1Hex(bytes),
                        rawSize = bytes.size.toLong(),
                        timestampSec = 1_700_000_000L,
                        persistState = CloudStoragePersistState.PERSISTED,
                        machineName = "PC-MAIN",
                    )
                },
            )
        }

        override fun getAppQuota(appId: Int): SteamCloudQuota =
            SteamCloudQuota(maxBytes = 10 * 1024 * 1024L, maxNumFiles = 100)

        override fun downloadFile(
            appId: Int,
            cloudPath: String,
            expectedSha1Hex: String,
            expectedRawSize: Long,
            isCancelled: () -> Boolean,
        ): ByteArray = files.getValue(cloudPath)

        override fun uploadBatch(
            appId: Int,
            machineName: String,
            uploads: List<CloudUploadPayload>,
            deletes: List<String>,
            isCancelled: () -> Boolean,
            onFileProgress: ((Int, Int, Long, Long, String?) -> Unit)?,
        ): CloudBatchUploadResult {
            failNextWith?.let {
                failNextWith = null
                throw it
            }
            lastUploadedPaths = uploads.map { it.cloudPath }
            lastDeletedPaths = deletes
            for (d in deletes) files.remove(d)
            for (u in uploads) files[u.cloudPath] = u.rawBytes
            changeNumber++
            return CloudBatchUploadResult(
                newChangeNumber = changeNumber,
                uploadedCount = uploads.size,
                deletedCount = deletes.size,
                bytesUploaded = uploads.sumOf { it.rawBytes.size.toLong() },
            )
        }
    }

    private fun gameRecord(appId: Int) = SteamGameRecord(
        appId = appId,
        title = "TestGame",
        developer = null,
        publisher = null,
        summary = null,
        changeNumber = 1,
        owned = true,
        isFreeToPlay = false,
        priceDisplay = null,
        hasWindowsSupport = true,
        unsupportedAntiCheat = null,
        branches = emptyList(),
        launchEntries = emptyList(),
        artwork = SteamArtworkUrls(emptyList(), emptyList(), emptyList()),
        cloudSavePaths = listOf(
            SteamSaveFileRule(root = "WinMyDocuments", path = "TestGame", pattern = "*.sav", recursive = false),
        ),
    )

    private fun fakePrefs(
        mode: SteamRuntimeMode = SteamRuntimeMode.ONLINE_DOCKHOST,
        customId: Long? = null,
    ): SteamRuntimePrefs {
        // Build a lightweight in-memory prefs via a Mockito-free Context stub is messy on pure JVM;
        // use an anonymous SharedPreferences? We only read mode + hasOfflineSteamIdMismatch in sync().
        return SteamRuntimePrefs.forTesting(mode = mode, customOfflineSteamId64 = customId)
    }

    @Test
    fun `downloads Auto-Cloud + remote storage, clears dockhost remotecache, uploads edits, and handles offline`() {
        val steamId64 = 76561199102709678L // steam3 = 1142443950
        val appId = 588430
        val vault = FakeVault(SteamCredentials("user", steamId64, "tok", personaName = "Sky"))
        val transport = FakeCloudTransport().apply {
            files["%WinMyDocuments%TestGame/slot1.sav"] = "cloud-auto-v1".toByteArray()
            files["profile.dat"] = "cloud-remote-v1".toByteArray()
        }
        val stateStore = SteamCloudStateStore(tmp.newFolder("state"))
        val fsRoot = tmp.newFolder("broker")
        // Pre-seed stale dockhost remotecache.vdf to verify cleanup after remote/ download.
        val staleCache = File(fsRoot, "runtime/valve-steam/userdata/1142443950/$appId/remotecache.vdf").apply {
            parentFile?.mkdirs()
            writeText("stale")
        }
        val access = DirCloudSaveAccess(fsRoot)
        val mgr = SteamCloudSyncManager(
            vault = vault,
            prefs = fakePrefs(SteamRuntimeMode.ONLINE_DOCKHOST),
            transport = transport,
            stateStore = stateStore,
            lookupGame = { id, _ -> gameRecord(id) },
            machineNameProvider = { "Amphora-Y700" },
            clock = { 10_000L },
        )

        // 1. Pre-launch DOWNLOAD pulls both Auto-Cloud and ISteamRemoteStorage files & clears remotecache.vdf.
        val dlReq = SyncRequest().apply {
            sourceGameId = appId.toString()
            direction = SyncDirection.DOWNLOAD
            resolution = SyncResolution.AUTO
            allowMetered = true
        }
        val dlRes = mgr.sync(dlReq, access, { _, _, _, _, _, _ -> }, { false })
        assertEquals(SyncStatus.SYNCED, dlRes.status)
        assertEquals(2, dlRes.downloadedFiles)
        assertArrayEquals("cloud-auto-v1".toByteArray(), File(fsRoot, "documents/TestGame/slot1.sav").readBytes())
        assertArrayEquals(
            "cloud-remote-v1".toByteArray(),
            File(fsRoot, "runtime/valve-steam/userdata/1142443950/$appId/remote/profile.dat").readBytes(),
        )
        assertFalse("stale remotecache.vdf must be removed", staleCache.exists())

        // 2. Edit local Auto-Cloud save -> offline upload marks PENDING_UPLOAD.
        File(fsRoot, "documents/TestGame/slot1.sav").writeText("local-auto-v2")
        transport.failNextWith = SteamException(SteamErrorCode.NETWORK, "offline", retryable = true)
        val upReq = SyncRequest().apply {
            sourceGameId = appId.toString()
            direction = SyncDirection.UPLOAD
            resolution = SyncResolution.AUTO
            allowMetered = true
        }
        val offlineRes = mgr.sync(upReq, access, { _, _, _, _, _, _ -> }, { false })
        assertEquals(SyncStatus.PENDING_UPLOAD, offlineRes.status)
        assertTrue(stateStore.load(steamId64, appId)!!.pendingUpload)

        // 3. Back online before next launch -> DOWNLOAD flushes pending upload cleanly!
        val flushRes = mgr.sync(dlReq, access, { _, _, _, _, _, _ -> }, { false })
        assertEquals(SyncStatus.SYNCED, flushRes.status)
        assertEquals(1, flushRes.uploadedFiles)
        assertEquals(listOf("%WinMyDocuments%TestGame/slot1.sav"), transport.lastUploadedPaths)
        assertArrayEquals("local-auto-v2".toByteArray(), transport.files["%WinMyDocuments%TestGame/slot1.sav"])
        assertFalse(stateStore.load(steamId64, appId)!!.pendingUpload)
    }

    @Test
    fun `blocks cloud sync when OFFLINE_COLDCLIENT pins a mismatched custom SteamID64`() {
        val steamId64 = 76561199102709678L
        val mgr = SteamCloudSyncManager(
            vault = FakeVault(SteamCredentials("user", steamId64, "tok")),
            prefs = fakePrefs(SteamRuntimeMode.OFFLINE_COLDCLIENT, customId = 76561198000000001L),
            transport = FakeCloudTransport(),
            stateStore = SteamCloudStateStore(tmp.newFolder("state2")),
            lookupGame = { id, _ -> gameRecord(id) },
        )
        val res = mgr.sync(
            SyncRequest().apply {
                sourceGameId = "588430"
                direction = SyncDirection.DOWNLOAD
                resolution = SyncResolution.AUTO
                allowMetered = true
            },
            DirCloudSaveAccess(tmp.newFolder("broker2")),
            { _, _, _, _, _, _ -> },
            { false },
        )
        assertEquals(SyncStatus.SKIPPED_UNSUPPORTED, res.status)
        assertNull(res.localSummary)
    }

    @Test
    fun `BrokerCloudSaveAccess propagates broker scan errors and sync never wipes cloud on scan failure`() {
        val failingBroker = FileBroker(
            object : IFileBroker.Stub() {
                override fun open(relPath: String, mode: Int) = error("unused")
                override fun rename(fromRel: String, toRel: String) = false
                override fun delete(relPath: String, recursive: Boolean) = false
                override fun stat(relPath: String): FileStat = throw SecurityException("broker revoked")
                override fun list(relPath: String, pageToken: String?, pageSize: Int): FileListPage =
                    throw IllegalStateException("I/O error listing $relPath")
                override fun allocatableBytes() = 0L
            },
        )
        val brokerAccess = BrokerCloudSaveAccess(failingBroker)
        assertThrows(SecurityException::class.java) { brokerAccess.stat("documents/TestGame") }
        assertThrows(IllegalStateException::class.java) { brokerAccess.listAll("documents/TestGame") }

        val steamId64 = 76561199102709678L
        val appId = 588430
        val vault = FakeVault(SteamCredentials("user", steamId64, "tok", personaName = "Sky"))
        val transport = FakeCloudTransport().apply {
            files["%WinMyDocuments%TestGame/slot1.sav"] = "cloud-save-v1".toByteArray()
        }
        val stateStore = SteamCloudStateStore(tmp.newFolder("state-err"))
        val fsRoot = tmp.newFolder("broker-err")
        val normalAccess = DirCloudSaveAccess(fsRoot)
        val mgr = SteamCloudSyncManager(
            vault = vault,
            prefs = fakePrefs(SteamRuntimeMode.DIRECT),
            transport = transport,
            stateStore = stateStore,
            lookupGame = { id, _ -> gameRecord(id) },
            clock = { 10_000L },
        )

        // Establish a clean baseline first.
        val dlReq = SyncRequest().apply {
            sourceGameId = appId.toString()
            direction = SyncDirection.DOWNLOAD
            resolution = SyncResolution.AUTO
            allowMetered = true
        }
        assertEquals(SyncStatus.SYNCED, mgr.sync(dlReq, normalAccess, { _, _, _, _, _, _ -> }, { false }).status)

        // Now simulate a broker listAll() failure during post-session UPLOAD.
        val failingListAccess = object : CloudSaveAccess by normalAccess {
            override fun listAll(relPath: String): List<FileStat> =
                throw IllegalStateException("directory unreadable: $relPath")
        }
        val upReq = SyncRequest().apply {
            sourceGameId = appId.toString()
            direction = SyncDirection.UPLOAD
            resolution = SyncResolution.AUTO
            allowMetered = true
        }
        val errRes = mgr.sync(upReq, failingListAccess, { _, _, _, _, _, _ -> }, { false })
        assertEquals(SyncStatus.ERROR, errRes.status)
        assertTrue("Scan error must never trigger cloud deletes", transport.lastDeletedPaths.isEmpty())
        assertTrue("Cloud save must remain intact", "%WinMyDocuments%TestGame/slot1.sav" in transport.files)

        // Now simulate a fresh prefix / reinstall where local directory is empty despite persisted baseline.
        assertTrue(File(fsRoot, "documents/TestGame/slot1.sav").delete())
        val uploadEmptyRes = mgr.sync(upReq, normalAccess, { _, _, _, _, _, _ -> }, { false })
        assertEquals(SyncStatus.CONFLICT, uploadEmptyRes.status)
        assertTrue("Empty local on UPLOAD must never wipe cloud", transport.lastDeletedPaths.isEmpty())
        assertTrue("Cloud save must remain intact", "%WinMyDocuments%TestGame/slot1.sav" in transport.files)
    }

    @Test
    fun `syncs paired sibling files while ignoring unpaired files with same extension`() {
        val steamId64 = 76561199102709678L
        val appId = 400 // Portal: *.sav + siblings "tga"
        val vault = FakeVault(SteamCredentials("user", steamId64, "tok", personaName = "Sky"))
        val transport = FakeCloudTransport()
        val stateStore = SteamCloudStateStore(tmp.newFolder("state-siblings"))
        val fsRoot = tmp.newFolder("broker-siblings")
        val saveDir = File(fsRoot, "game/portal/SAVE").apply { mkdirs() }
        File(saveDir, "autosave.sav").writeText("save-v1")
        File(saveDir, "autosave.tga").writeText("thumb-v1")
        File(saveDir, "autosave.txt").writeText("meta-v1")
        File(saveDir, "unpaired.tga").writeText("should-not-upload")

        val portalRecord = gameRecord(appId).copy(
            cloudSavePaths = listOf(
                SteamSaveFileRule(
                    root = "gameinstall",
                    path = "portal/SAVE",
                    pattern = "*.sav",
                    recursive = false,
                    siblings = listOf("tga", "txt"),
                ),
            ),
        )
        val access = DirCloudSaveAccess(fsRoot)
        val mgr = SteamCloudSyncManager(
            vault = vault,
            prefs = fakePrefs(SteamRuntimeMode.DIRECT),
            transport = transport,
            stateStore = stateStore,
            lookupGame = { _, _ -> portalRecord },
            clock = { 20_000L },
        )

        val upReq = SyncRequest().apply {
            sourceGameId = appId.toString()
            direction = SyncDirection.UPLOAD
            resolution = SyncResolution.AUTO
            allowMetered = true
        }
        val upRes = mgr.sync(upReq, access, { _, _, _, _, _, _ -> }, { false })
        assertEquals(SyncStatus.SYNCED, upRes.status)
        assertEquals(3, upRes.uploadedFiles)
        assertEquals(
            setOf(
                "%gameinstall%portal/SAVE/autosave.sav",
                "%gameinstall%portal/SAVE/autosave.tga",
                "%gameinstall%portal/SAVE/autosave.txt",
            ),
            transport.files.keys,
        )
        assertFalse("%gameinstall%portal/SAVE/unpaired.tga" in transport.files)

        // Add second save + remove autosave.sav -> autosave.tga/txt become unpaired and are deleted from cloud.
        File(saveDir, "quick.sav").writeText("quick-v1")
        File(saveDir, "quick.tga").writeText("quick-thumb")
        assertTrue(File(saveDir, "autosave.sav").delete())
        val upRes2 = mgr.sync(upReq, access, { _, _, _, _, _, _ -> }, { false })
        assertEquals(SyncStatus.SYNCED, upRes2.status)
        assertEquals(
            setOf(
                "%gameinstall%portal/SAVE/quick.sav",
                "%gameinstall%portal/SAVE/quick.tga",
            ),
            transport.files.keys,
        )
    }
}
