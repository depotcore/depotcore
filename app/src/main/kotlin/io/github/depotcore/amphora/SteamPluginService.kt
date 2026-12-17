package io.github.depotcore.amphora

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelFileDescriptor
import build.amphora.plugin.ArtworkKind
import build.amphora.plugin.Capability
import build.amphora.plugin.CatalogFeed
import build.amphora.plugin.CatalogPage
import build.amphora.plugin.FileBroker
import build.amphora.plugin.GameSourcePluginService
import build.amphora.plugin.HostInfo
import build.amphora.plugin.InstallCallback
import build.amphora.plugin.InstallRequest
import build.amphora.plugin.LaunchPlan
import build.amphora.plugin.LaunchPrepareRequest
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.PluginInfo
import build.amphora.plugin.SourceGame
import build.amphora.plugin.SyncProgress
import build.amphora.plugin.SyncRequest
import build.amphora.plugin.SyncResult
import build.amphora.plugin.pluginError
import io.github.depotcore.core.SteamDepotDownloader
import io.github.depotcore.core.SteamException
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.core.SteamManifestCache
import io.github.depotcore.launch.offline.ColdClientLaunchPreparer
import io.github.depotcore.launch.offline.OfflineSteamIdentity
import io.github.depotcore.steam.AndroidKeystoreCredentialVault
import io.github.depotcore.steam.JavaSteamDepotSource
import io.github.depotcore.steam.SteamCatalogRepository
import io.github.depotcore.steam.SteamCloudStateStore
import io.github.depotcore.steam.SteamSessionManager
import io.github.depotcore.steam.SteamStoreHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Standalone Steam Companion APK service implementing Amphora Game Source Plugin Protocol v1.0.
 *
 * Delegates all Steam CM/PICS/CDN/Depot logic to the standalone `:steam-sdk` library module and
 * bridges only AIDL Parcelables, Keystore credentials, UIDT job anchor, and `FileBroker` I/O.
 */
class SteamPluginService : GameSourcePluginService() {
    override val pluginId: String = PLUGIN_ID
    override val displayName: String get() = getString(R.string.plugin_name)
    override val implVersion: String by lazy {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0"
    }
    override val capabilities: Int =
        Capability.CATALOG or Capability.INSTALL or Capability.SEARCH or Capability.FEEDS or
            Capability.CLOUD_SYNC or Capability.LAUNCH_PREPARE

    private val vault by lazy { sharedVault(applicationContext) }
    private val approvals by lazy { sharedHostApprovals(applicationContext) }
    private val catalog by lazy { sharedCatalog(applicationContext) }
    private val coordinator by lazy { sharedCoordinator(applicationContext) }
    private val launchPreparer by lazy { sharedLaunchPreparer(applicationContext) }
    private val cloudSyncManager by lazy { sharedCloudSyncManager(applicationContext) }

    @Volatile private var lastHostLocale: String = Locale.getDefault().toLanguageTag()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            approvals.invalidateCache()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(packageReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(packageReceiver, filter)
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(packageReceiver) }
        approvals.invalidateCache()
        super.onDestroy()
    }

    private fun requireApprovedHost(callerUid: Int) {
        if (!approvals.isApproved(callerUid)) {
            throw SecurityException("Caller uid $callerUid is not authorized to access DepotCore Steam")
        }
    }

    override fun onHandshake(callerUid: Int, host: HostInfo): PluginInfo = PluginInfo().apply {
        host.locale?.takeIf { it.isNotBlank() }?.let { lastHostLocale = it }
        val hostApproved = approvals.isApproved(callerUid)
        val configured = vault.hasStoredSession()
        val ready = hostApproved && configured
        state = if (ready) PluginInfo.STATE_READY else PluginInfo.STATE_NEEDS_SETUP
        // Never expose the signed-in Steam account name to an unapproved caller.
        accountName = if (ready) vault.cachedAccountDisplayName() else null
        setupHint = when {
            !hostApproved -> getString(R.string.setup_hint_approve_host)
            !configured -> getString(R.string.setup_hint)
            else -> null
        }
        // C5: Always offer setupIntent (even when READY) so the host has a permanent Account/Settings entry.
        val intent = Intent(this@SteamPluginService, SteamSetupActivity::class.java)
            .putExtra(SteamSetupActivity.EXTRA_CALLER_UID, callerUid)
        setupIntent = PendingIntent.getActivity(
            this@SteamPluginService,
            callerUid,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        feeds = BROWSE_FEEDS.map { spec ->
            CatalogFeed().apply {
                id = spec.id
                label = getString(spec.labelRes)
            }
        }
    }

    override fun onListGames(callerUid: Int, pageToken: String?, pageSize: Int): CatalogPage = translateSdkErrors {
        requireApprovedHost(callerUid)
        // pageToken == null is only the first page, not a user-requested refresh. Forcing a full
        // PICS refresh here made every catalog open pay for the entire library again and could
        // exceed the protocol's 10 s synchronous-call budget on large accounts.
        val games = catalog.getLibrary(forceRefresh = false, localeTag = lastHostLocale)
        CatalogSlicer.slice(games.map(::toSummary), pageToken, pageSize)
    }

    override fun onSearchGames(callerUid: Int, query: String, pageToken: String?, pageSize: Int): CatalogPage =
        translateSdkErrors {
            requireApprovedHost(callerUid)
            val clean = query.trim()
            if (clean.isEmpty()) return@translateSdkErrors onListGames(callerUid, pageToken, pageSize)
            val start = pageToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val (found, nextStart) = catalog.searchGamesPage(
                query = clean,
                localeTag = lastHostLocale,
                start = start,
                pageSize = pageSize,
            )
            val summaries = found.map(::toSummary)
            val sliced = CatalogSlicer.slice(summaries, pageToken = null, pageSize = summaries.size.coerceAtLeast(1))
            val fitCount = sliced.games.size
            sliced.nextPageToken = when {
                fitCount < summaries.size -> (start + fitCount).toString()
                nextStart != null -> nextStart.toString()
                else -> null
            }
            sliced
        }

    override fun onListFeedGames(callerUid: Int, feedId: String, pageToken: String?, pageSize: Int): CatalogPage =
        translateSdkErrors {
            requireApprovedHost(callerUid)
            if (BROWSE_FEEDS.none { it.id == feedId }) {
                fail(PluginError.CODE_NOT_FOUND, R.string.error_not_found)
            }
            val items = catalog.getFeedGames(feedId, localeTag = lastHostLocale)
            CatalogSlicer.slice(items.map(::toSummary), pageToken, pageSize)
        }

    override fun onGetGame(callerUid: Int, sourceGameId: String): SourceGame? = translateSdkErrors {
        requireApprovedHost(callerUid)
        val appId = sourceGameId.toIntOrNull()?.takeIf { it > 0 } ?: return@translateSdkErrors null
        val game = catalog.getGame(appId, localeTag = lastHostLocale) ?: return@translateSdkErrors null
        SteamPluginMappers.toDetail(
            game = game,
            noWindowsMsg = getString(R.string.unsupported_no_windows),
            antiCheatMsg = { ac -> getString(R.string.unsupported_anticheat, ac) },
            defaultBranchLabel = { build -> getString(R.string.variant_default_branch, build) },
            branchLabel = { name, build -> getString(R.string.variant_branch, name, build) },
        )
    }

    override fun onOpenArtwork(callerUid: Int, sourceGameId: String, kind: String): ParcelFileDescriptor? {
        requireApprovedHost(callerUid)
        if (kind != ArtworkKind.COVER && kind != ArtworkKind.ICON && kind != ArtworkKind.HERO &&
            kind != ARTWORK_KIND_LOGO
        ) {
            return null
        }
        val appId = sourceGameId.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val urls = catalog.lookupArtworkUrls(appId)
        val candidates = when (kind) {
            ArtworkKind.HERO -> urls.heroCandidates
            ArtworkKind.ICON -> urls.iconCandidates
            ARTWORK_KIND_LOGO -> urls.logoCandidates.ifEmpty {
                listOf(
                    "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/logo.png",
                    "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/$appId/logo.png",
                )
            }
            else -> urls.coverCandidates
        }
        if (candidates.isEmpty()) return null
        return createArtworkPipe { out ->
            sharedStoreHttp.streamArtwork(candidates, out)
        }
    }

    override fun onStartInstall(callerUid: Int, req: InstallRequest, sink: FileBroker, cb: InstallCallback): String =
        translateSdkErrors {
            requireApprovedHost(callerUid)
            val appId = req.sourceGameId?.toIntOrNull()?.takeIf { it > 0 }
                ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_not_found)
            val locale = req.locale?.takeIf { it.isNotBlank() } ?: lastHostLocale
            // Host normally calls getGame() before startInstall(); prefer that already-parsed record
            // so the Binder call does not block on a fresh PICS round-trip.
            val game = catalog.getCachedGame(appId, localeTag = locale)?.takeIf { it.branches.isNotEmpty() }
                ?: catalog.getGame(appId, localeTag = locale)
                ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_not_found)
            if (!game.owned) {
                if (!game.isFreeToPlay || !catalog.claimFreeLicense(appId)) {
                    fail(PluginError.CODE_UNSUPPORTED, R.string.error_not_owned)
                }
            }
            val branch = game.branches.firstOrNull { it.name == req.variantId }
                ?: fail(PluginError.CODE_NOT_FOUND, R.string.error_not_found)
            if (!game.hasWindowsSupport || branch.depots.isEmpty()) {
                fail(PluginError.CODE_UNSUPPORTED, R.string.error_unsupported)
            }
            coordinator.start(callerUid, game, branch, req, sink, cb)
        }

    override fun onAttachInstall(callerUid: Int, installId: String, sink: FileBroker, cb: InstallCallback) =
        translateSdkErrors {
            requireApprovedHost(callerUid)
            coordinator.attach(callerUid, installId, sink, cb)
        }

    override fun onControlInstall(callerUid: Int, installId: String, action: Int) = translateSdkErrors {
        requireApprovedHost(callerUid)
        coordinator.control(callerUid, installId, action)
    }

    override fun onHostDisconnected(callerUid: Int, installId: String) =
        coordinator.onHostDisconnected(callerUid, installId)

    override fun onPrepareLaunch(
        callerUid: Int,
        req: LaunchPrepareRequest,
        runtimeDir: FileBroker,
        sessionDir: FileBroker,
    ): LaunchPlan? = translateSdkErrors {
        requireApprovedHost(callerUid)
        launchPreparer.prepare(callerUid, req, runtimeDir, sessionDir)
    }

    override fun onSessionEnded(callerUid: Int, sessionId: String, sourceGameId: String) {
        requireApprovedHost(callerUid)
        android.util.Log.i("SteamPluginService", "Session ended: $sessionId (appId=$sourceGameId)")
    }

    override fun onSyncSaves(callerUid: Int, req: SyncRequest, saves: FileBroker, progress: SyncProgress): SyncResult =
        translateSdkErrors {
            requireApprovedHost(callerUid)
            cloudSyncManager.sync(req, saves, progress)
        }

    private inline fun <T> translateSdkErrors(block: () -> T): T = try {
        block()
    } catch (e: SteamException) {
        throw SteamPluginMappers.toPluginException(e) { code -> errorMessage(applicationContext, code) }
    }

    private fun toSummary(game: SteamGameRecord): SourceGame = SteamPluginMappers.toSummary(
        game = game,
        noWindowsMsg = getString(R.string.unsupported_no_windows),
        antiCheatMsg = { ac -> getString(R.string.unsupported_anticheat, ac) },
    )

    private fun fail(code: Int, messageRes: Int, retryable: Boolean = false): Nothing =
        throw PluginException(pluginError(code, getString(messageRes), retryable = retryable))

    private data class FeedSpec(val id: String, val labelRes: Int)

    companion object {
        const val PLUGIN_ID = "io.github.depotcore.steam"
        private const val VAULT_PREFS = "steam_credentials_v1"
        private const val VAULT_KEY_ALIAS = "depotcore_steam_vault_aes256_gcm"

        private val BROWSE_FEEDS = listOf(
            FeedSpec(SteamCatalogRepository.FEED_RECENTLY_PLAYED, R.string.feed_recently_played),
            FeedSpec(SteamCatalogRepository.FEED_TOP_SELLERS, R.string.feed_top_sellers),
            FeedSpec(SteamCatalogRepository.FEED_NEW_RELEASES, R.string.feed_new_releases),
            FeedSpec(SteamCatalogRepository.FEED_FREE_TO_PLAY, R.string.feed_free_to_play),
        )

        private val sharedStoreHttp = SteamStoreHttpClient()
        private val taskExecutor = Executors.newCachedThreadPool { r ->
            Thread(r, "steam-install").apply { isDaemon = true }
        }

        // 8 chunk + 2 prepare + 8 small-file (+ 2 headroom) lanes, kept inside OkHttp's 24-connection pool.
        private val chunkExecutor = Executors.newFixedThreadPool(20) { r ->
            Thread(r, "steam-chunk").apply { isDaemon = true }
        }

        private var sessionManager: SteamSessionManager? = null
        private var catalogRepo: SteamCatalogRepository? = null
        private var installStoreInstance: SteamInstallStore? = null
        private var installCoordinator: AmphoraInstallCoordinator? = null
        private var launchPreparerInstance: SteamLaunchPreparer? = null
        private var cloudSyncInstance: SteamCloudSyncManager? = null
        private var hostApprovalsInstance: HostApprovals? = null

        @Synchronized
        internal fun sharedInstallStore(context: Context): SteamInstallStore =
            installStoreInstance ?: SteamInstallStore(File(context.applicationContext.filesDir, "installs.json")).also {
                installStoreInstance = it
            }

        internal fun sharedRuntimePrefs(context: Context): SteamRuntimePrefs =
            SteamRuntimePrefs(context.applicationContext)

        @Synchronized
        internal fun sharedHostApprovals(context: Context): HostApprovals =
            hostApprovalsInstance ?: HostApprovals.create(context.applicationContext).also {
                hostApprovalsInstance = it
            }

        @Synchronized
        internal fun sharedLaunchPreparer(context: Context): SteamLaunchPreparer {
            val appCtx = context.applicationContext
            return launchPreparerInstance ?: SteamLaunchPreparer(
                prefs = sharedRuntimePrefs(appCtx),
                provisioner = SteamRuntimeProvisioner(appCtx),
                coldClientPreparer = ColdClientLaunchPreparer(
                    context = appCtx,
                    identityProvider = {
                        val creds = sharedVault(appCtx).load()
                        sharedRuntimePrefs(appCtx).resolveOfflineIdentity(
                            signedInName = creds?.displayName,
                            signedInSteamId64 = creds?.steamId64,
                        )
                    },
                ),
                vault = sharedVault(appCtx),
                sessionManager = sharedSessionManager(appCtx),
                catalog = sharedCatalog(appCtx),
                installStore = sharedInstallStore(appCtx),
            ).also { launchPreparerInstance = it }
        }

        @Synchronized
        internal fun sharedCloudSyncManager(context: Context): SteamCloudSyncManager {
            val appCtx = context.applicationContext
            return cloudSyncInstance ?: SteamCloudSyncManager.create(
                vault = sharedVault(appCtx),
                prefs = sharedRuntimePrefs(appCtx),
                sessionManager = sharedSessionManager(appCtx),
                catalog = sharedCatalog(appCtx),
                stateStore = SteamCloudStateStore(File(appCtx.filesDir, "cloud-state")),
            ).also { cloudSyncInstance = it }
        }

        internal fun sharedVault(context: Context): AndroidKeystoreCredentialVault =
            AndroidKeystoreCredentialVault(context.applicationContext, VAULT_PREFS, VAULT_KEY_ALIAS)

        @Synchronized
        internal fun sharedSessionManager(context: Context): SteamSessionManager {
            val appCtx = context.applicationContext
            return sessionManager ?: SteamSessionManager(
                vault = sharedVault(appCtx),
                cmCacheFile = File(appCtx.cacheDir, "steam_cm_servers.bin"),
                deviceNamePrefix = "Amphora",
            ).also { sessionManager = it }
        }

        @Synchronized
        internal fun sharedCatalog(context: Context): SteamCatalogRepository {
            val appCtx = context.applicationContext
            return catalogRepo ?: SteamCatalogRepository(
                sessionManager = sharedSessionManager(appCtx),
                storeHttp = sharedStoreHttp,
                picsCacheDir = File(appCtx.cacheDir, "pics_cache"),
            ).also { catalogRepo = it }
        }

        @Synchronized
        internal fun sharedCoordinator(context: Context): AmphoraInstallCoordinator {
            val appCtx = context.applicationContext
            return installCoordinator ?: run {
                val store = sharedInstallStore(appCtx)
                val downloader = SteamDepotDownloader(
                    taskExecutor = taskExecutor,
                    chunkExecutor = chunkExecutor,
                    depotSource = JavaSteamDepotSource(
                        sessionManager = sharedSessionManager(appCtx),
                        manifestCache = SteamManifestCache(File(appCtx.cacheDir, "manifest_cache")),
                    ),
                    checkpointStore = store,
                    maxConcurrentChunks = 8,
                )
                AmphoraInstallCoordinator(
                    downloader = downloader,
                    store = store,
                    gameLookup = { appId, locale -> sharedCatalog(appCtx).getGame(appId, locale) },
                    message = { code -> errorMessage(appCtx, code) },
                    anchor = SteamTransferJobService.createAnchor(
                        context = appCtx,
                        notificationTitle = appCtx.getString(R.string.plugin_name),
                        channelName = appCtx.getString(R.string.notif_channel_name),
                        isRunning = ::isInstallRunning,
                    ),
                )
            }.also { installCoordinator = it }
        }

        fun invalidateCaches() {
            catalogRepo?.invalidate()
            hostApprovalsInstance?.invalidateCache()
        }

        fun isInstallRunning(installId: String): Boolean = installCoordinator?.isRunning(installId) == true

        private const val ARTWORK_KIND_LOGO = "logo"

        private fun errorMessage(context: Context, code: Int): String = context.getString(
            when (code) {
                PluginError.CODE_NEEDS_SETUP -> R.string.error_needs_setup
                PluginError.CODE_NETWORK -> R.string.error_network
                PluginError.CODE_STORAGE -> R.string.error_storage
                PluginError.CODE_NOT_FOUND -> R.string.error_not_found
                PluginError.CODE_UNSUPPORTED -> R.string.error_unsupported
                PluginError.CODE_CORRUPT -> R.string.error_corrupt
                PluginError.CODE_IO -> R.string.error_io
                else -> R.string.error_unknown
            },
        )
    }
}
