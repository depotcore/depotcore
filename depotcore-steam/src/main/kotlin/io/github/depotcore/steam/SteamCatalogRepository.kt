package io.github.depotcore.steam

import android.util.Log
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesPlayerSteamclient.CPlayer_GetOwnedGames_Request
import `in`.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest
import `in`.dragonbra.javasteam.types.KeyValue
import io.github.depotcore.core.SteamArtworkUrls
import io.github.depotcore.core.SteamErrorCode
import io.github.depotcore.core.SteamException
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.core.SteamLaunchResolver
import io.github.depotcore.core.SteamStoreSearch
import io.github.depotcore.core.StoreItemHit
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Fetches and caches the user's Steam library via `Player.GetOwnedGames` + `LicenseList` + PICS.
 *
 * Community engineering safeguards:
 * - Persists PICS AppInfo VDFs on disk via [SteamPicsCache] (when [picsCacheDir] is provided) so
 *   large Steam libraries don't re-fetch every title across process restarts.
 * - Batches `PICSGetProductInfo` in chunks of 25 apps with a 45s job timeout (preventing CM HOL).
 * - Pauses full PICS refreshes while any depot download is active (`sessionManager.hasActiveDownloads()`).
 * - Lazily hydrates account entitlements before single-app `getGame()` calls so DLC depot filtering
 *   is always accurate even when the user opens a store/search game before loading their library.
 */
class SteamCatalogRepository(
    private val sessionManager: SteamSessionManager,
    private val storeHttp: SteamStoreHttpClient = SteamStoreHttpClient(),
    picsCacheDir: File? = null,
) {
    private data class OwnedGameHint(
        val appId: Int,
        val name: String,
        val iconHash: String?,
        val playtimeMinutes: Int,
        val lastPlayedEpochSec: Long,
    )

    private val picsCache = picsCacheDir?.let(::SteamPicsCache)
    private val lock = Any()
    private var lastSyncAccount: String? = null
    private var lastSyncAtMs: Long = 0L
    private var lastLibraryLanguage: String? = null
    private var entitlementsHydratedForAccount: String? = null
    private var ownedAppIds: Set<Int> = emptySet()
    private var ownedDepotIds: Set<Int> = emptySet()
    private var ownedHintsByApp: Map<Int, OwnedGameHint> = emptyMap()
    private val rawAppInfo = LinkedHashMap<Int, Pair<Int, KeyValue>>()
    private val cachedLibrary = ArrayList<SteamGameRecord>()
    private val knownGames = LinkedHashMap<Int, SteamGameRecord>()
    private val parsedLanguageByApp = HashMap<Int, String>()
    private val gameFetchedAtMs = HashMap<Int, Long>()
    private var steamPlayCompatByApp: Map<Int, SteamPlayCompatRule> = emptyMap()
    private var steamPlayCompatFetchedAtMs: Long = 0L

    fun invalidate(clearDiskPicsCache: Boolean = false) = synchronized(lock) {
        lastSyncAccount = null
        lastSyncAtMs = 0L
        lastLibraryLanguage = null
        entitlementsHydratedForAccount = null
        ownedAppIds = emptySet()
        ownedDepotIds = emptySet()
        ownedHintsByApp = emptyMap()
        rawAppInfo.clear()
        cachedLibrary.clear()
        knownGames.clear()
        parsedLanguageByApp.clear()
        gameFetchedAtMs.clear()
        steamPlayCompatByApp = emptyMap()
        steamPlayCompatFetchedAtMs = 0L
        if (clearDiskPicsCache) picsCache?.clear()
    }

    /**
     * Memory-only lookup of Valve's `Steam Play 2.0 Manifests` (`891390`) compatibility hints for
     * [appId]. Hydrated lazily from disk cache or during library sync; never blocks on network I/O.
     */
    fun getCachedSteamPlayCompat(appId: Int): SteamPlayCompatRule? {
        synchronized(lock) {
            if (steamPlayCompatByApp.isNotEmpty()) return steamPlayCompatByApp[appId]
        }
        val cached = picsCache?.get(SteamPlayCompatParser.STEAMPLAY_MANIFEST_APP_ID) ?: return null
        val parsed = SteamPlayCompatParser.parseManifest(cached.second)
        synchronized(lock) {
            rawAppInfo.putIfAbsent(SteamPlayCompatParser.STEAMPLAY_MANIFEST_APP_ID, cached)
            if (steamPlayCompatByApp.isEmpty()) {
                steamPlayCompatByApp = parsed
            }
            return steamPlayCompatByApp[appId]
        }
    }

    fun getLibrary(forceRefresh: Boolean, localeTag: String): List<SteamGameRecord> {
        val session = sessionManager.ensureLoggedIn()
        val preferredLang = SteamLaunchResolver.steamLanguageForLocale(localeTag)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val cacheFresh = !forceRefresh &&
                lastSyncAccount == session.credentials.accountName &&
                cachedLibrary.isNotEmpty() &&
                (now - lastSyncAtMs < LIBRARY_TTL_MS || sessionManager.hasActiveDownloads())
            val busyWithCache = sessionManager.hasActiveDownloads() && cachedLibrary.isNotEmpty()
            if (cacheFresh || busyWithCache) {
                if (lastLibraryLanguage == preferredLang) {
                    return cachedLibrary.toList()
                }
                if (rawAppInfo.isNotEmpty() && ownedAppIds.isNotEmpty()) {
                    return rebuildLibraryLocked(preferredLang)
                }
                return cachedLibrary.toList()
            }
        }

        val (hints, allOwnedApps, pkgDepots) = hydrateEntitlements(session, force = true)

        // Warm in-memory map from persistent disk PICS cache first, check PICS changeNumber
        // deltas so stale on-disk entries are evicted, then fetch missing/stale apps in batches.
        hydrateFromDiskCache(allOwnedApps)
        invalidateStaleAppInfo(session, allOwnedApps, forceRefresh)
        val missingApps = synchronized(lock) {
            allOwnedApps.filter { !rawAppInfo.containsKey(it) }
        }
        if (missingApps.isNotEmpty()) {
            fetchAndCacheAppInfo(session, missingApps)
        }

        // Resolve any depotfromapp parent apps referenced by owned titles.
        val depotFromRefs = synchronized(lock) {
            val refs = LinkedHashSet<Int>()
            for (appId in allOwnedApps) {
                val kv = rawAppInfo[appId]?.second ?: continue
                refs.addAll(SteamAppInfoParser.collectDepotFromApps(kv["depots"]))
            }
            refs
        }
        hydrateFromDiskCache(depotFromRefs)
        val missingRefs = synchronized(lock) {
            depotFromRefs.filter { !rawAppInfo.containsKey(it) }
        }
        if (missingRefs.isNotEmpty()) {
            fetchAndCacheAppInfo(session, missingRefs)
        }

        // Hydrate / refresh Valve's ownersonly Steam Play 2.0 Manifests (891390) inside the
        // user's authenticated CM session (24h TTL, persisted in SteamPicsCache).
        hydrateSteamPlayCompat(session)

        return synchronized(lock) {
            ownedHintsByApp = hints
            ownedAppIds = allOwnedApps
            ownedDepotIds = pkgDepots
            val built = rebuildLibraryLocked(preferredLang)
            lastSyncAccount = session.credentials.accountName
            lastSyncAtMs = System.currentTimeMillis()
            built
        }
    }

    private fun rebuildLibraryLocked(preferredLang: String): List<SteamGameRecord> {
        val built = ArrayList<SteamGameRecord>()
        val externalDepots = rawAppInfo.mapValues { it.value.second["depots"] }
        for (appId in ownedAppIds) {
            val pair = rawAppInfo[appId] ?: continue
            val hint = ownedHintsByApp[appId]
            val rec = SteamAppInfoParser.parseAppInfo(
                appId = appId,
                changeNumber = pair.first,
                root = pair.second,
                ownedAppIds = ownedAppIds,
                ownedDepotIds = ownedDepotIds,
                preferredLanguage = preferredLang,
                externalDepotsByApp = externalDepots,
                fallbackTitle = hint?.name,
                fallbackIconHash = hint?.iconHash,
                lastPlayedEpochSec = hint?.lastPlayedEpochSec ?: 0L,
                playtimeMinutes = hint?.playtimeMinutes ?: 0,
            ) ?: continue
            built += rec
        }
        built.sortWith(
            compareByDescending<SteamGameRecord> { it.lastPlayedEpochSec }
                .thenBy { it.title.lowercase(Locale.ROOT) },
        )
        cachedLibrary.clear()
        cachedLibrary.addAll(built)
        for (g in built) {
            knownGames[g.appId] = g
            parsedLanguageByApp[g.appId] = preferredLang
        }
        lastLibraryLanguage = preferredLang
        return built
    }

    /**
     * Returns the last parsed record without any CM/network work; null when not hydrated yet.
     * When [localeTag] resolves to a different Steam language than the cached parse and raw
     * AppInfo is already in memory, re-parses locally with zero network I/O.
     */
    fun getCachedGame(appId: Int, localeTag: String? = null): SteamGameRecord? = synchronized(lock) {
        val existing = knownGames[appId] ?: return null
        if (localeTag.isNullOrBlank()) return existing
        val preferredLang = SteamLaunchResolver.steamLanguageForLocale(localeTag)
        if (parsedLanguageByApp[appId] == preferredLang) return existing
        val pair = rawAppInfo[appId] ?: return existing
        val hint = ownedHintsByApp[appId]
        val externalDepots = rawAppInfo.mapValues { it.value.second["depots"] }
        val reparsed = SteamAppInfoParser.parseAppInfo(
            appId = appId,
            changeNumber = pair.first,
            root = pair.second,
            ownedAppIds = ownedAppIds,
            ownedDepotIds = ownedDepotIds,
            preferredLanguage = preferredLang,
            externalDepotsByApp = externalDepots,
            fallbackTitle = hint?.name ?: existing.title,
            fallbackIconHash = hint?.iconHash,
            lastPlayedEpochSec = hint?.lastPlayedEpochSec ?: existing.lastPlayedEpochSec,
            playtimeMinutes = hint?.playtimeMinutes ?: existing.playtimeMinutes,
        ) ?: return existing
        val merged = reparsed.copy(
            priceDisplay = if (!reparsed.owned && existing.priceDisplay != null) {
                existing.priceDisplay
            } else {
                reparsed.priceDisplay
            },
            isFreeToPlay = reparsed.isFreeToPlay || existing.isFreeToPlay,
        )
        knownGames[appId] = merged
        parsedLanguageByApp[appId] = preferredLang
        merged
    }

    fun getGame(appId: Int, localeTag: String, forceRefresh: Boolean = false): SteamGameRecord? {
        val preferredLang = SteamLaunchResolver.steamLanguageForLocale(localeTag)
        val now = System.currentTimeMillis()
        val hasDownloads = sessionManager.hasActiveDownloads()
        val isFresh = synchronized(lock) {
            val fetchedAt = gameFetchedAtMs[appId] ?: 0L
            !forceRefresh && (now - fetchedAt < GAME_DETAIL_TTL_MS || hasDownloads)
        }
        synchronized(lock) {
            knownGames[appId]?.takeIf { it.branches.isNotEmpty() || !it.owned }?.let { cached ->
                if (isFresh &&
                    rawAppInfo.containsKey(appId) &&
                    entitlementsHydratedForAccount != null &&
                    parsedLanguageByApp[appId] == preferredLang
                ) {
                    return cached
                }
            }
        }
        val session = sessionManager.ensureLoggedIn()
        // Ensure ownedAppIds / ownedDepotIds are hydrated even if getGame is called before getLibrary.
        hydrateEntitlements(session, force = forceRefresh)

        if (isFresh) {
            hydrateFromDiskCache(listOf(appId))
        }
        if (!isFresh && !hasDownloads) {
            fetchAndCacheAppInfo(session, listOf(appId))
        }
        if (synchronized(lock) { !rawAppInfo.containsKey(appId) }) {
            hydrateFromDiskCache(listOf(appId))
            if (synchronized(lock) { !rawAppInfo.containsKey(appId) }) {
                fetchAndCacheAppInfo(session, listOf(appId))
            }
        }
        val extraRefs = synchronized(lock) {
            val kv = rawAppInfo[appId]?.second ?: return null
            SteamAppInfoParser.collectDepotFromApps(kv["depots"])
        }
        if (extraRefs.isNotEmpty()) {
            if (!isFresh && !hasDownloads) {
                fetchAndCacheAppInfo(session, extraRefs.toList())
            } else {
                hydrateFromDiskCache(extraRefs)
                val missingExtra = synchronized(lock) { extraRefs.filter { !rawAppInfo.containsKey(it) } }
                if (missingExtra.isNotEmpty()) {
                    fetchAndCacheAppInfo(session, missingExtra)
                }
            }
        }

        return synchronized(lock) {
            val pair = rawAppInfo[appId] ?: return knownGames[appId]
            val hint = ownedHintsByApp[appId]
            val existing = knownGames[appId]
            val externalDepots = rawAppInfo.mapValues { it.value.second["depots"] }
            val parsed = SteamAppInfoParser.parseAppInfo(
                appId = appId,
                changeNumber = pair.first,
                root = pair.second,
                ownedAppIds = ownedAppIds,
                ownedDepotIds = ownedDepotIds,
                preferredLanguage = preferredLang,
                externalDepotsByApp = externalDepots,
                fallbackTitle = hint?.name ?: existing?.title,
                fallbackIconHash = hint?.iconHash,
                lastPlayedEpochSec = hint?.lastPlayedEpochSec ?: 0L,
                playtimeMinutes = hint?.playtimeMinutes ?: 0,
            ) ?: return existing
            val merged = if (existing != null) {
                parsed.copy(
                    priceDisplay = if (!parsed.owned && existing.priceDisplay != null) {
                        existing.priceDisplay
                    } else {
                        parsed.priceDisplay
                    },
                    isFreeToPlay = parsed.isFreeToPlay || existing.isFreeToPlay,
                )
            } else {
                parsed
            }
            knownGames[appId] = merged
            parsedLanguageByApp[appId] = preferredLang
            merged
        }
    }

    /** Claims a free Steam license for a Free-to-Play app so depot decryption keys become authorized. */
    fun claimFreeLicense(appId: Int): Boolean {
        val session = sessionManager.ensureLoggedIn()
        return try {
            val job = session.steamApps.requestFreeLicense(appId)
            job.timeout = 15_000L
            val cb = job.toFuture().get(15_000L, TimeUnit.MILLISECONDS)
            val ok = cb.result == EResult.OK
            if (ok) {
                synchronized(lock) {
                    ownedAppIds = ownedAppIds + appId + cb.grantedApps
                    knownGames[appId]?.let { existing ->
                        knownGames[appId] = existing.copy(owned = true, priceDisplay = null)
                    }
                }
            }
            ok
        } catch (e: Exception) {
            Log.w(TAG, "requestFreeLicense($appId) failed: ${e.message}")
            false
        }
    }

    fun searchGames(query: String, localeTag: String): List<SteamGameRecord> =
        searchGamesPage(query = query, localeTag = localeTag, start = 0).first

    fun searchGamesPage(
        query: String,
        localeTag: String,
        start: Int = 0,
        pageSize: Int = SteamStoreSearch.DEFAULT_PAGE_SIZE,
    ): Pair<List<SteamGameRecord>, Int?> {
        val page = storeHttp.searchStorePage(
            query = query,
            localeTag = localeTag,
            start = start,
            count = pageSize,
        )
        return mapStoreHits(page.items) to page.nextStart
    }

    fun getFeedGames(feedId: String, localeTag: String): List<SteamGameRecord> {
        if (feedId == FEED_RECENTLY_PLAYED) {
            val lib = getLibrary(forceRefresh = false, localeTag = localeTag)
            return lib.filter { it.lastPlayedEpochSec > 0L || it.playtimeMinutes > 0 }
                .sortedByDescending { it.lastPlayedEpochSec }
        }
        val locale = SteamStoreSearch.resolveLocale("", localeTag)
        val hits = storeHttp.fetchFeaturedFeed(
            feedId = feedId,
            language = locale.language,
            countryCode = locale.countryCode,
        )
        return mapStoreHits(hits)
    }

    fun lookupArtworkUrls(appId: Int): SteamArtworkUrls {
        synchronized(lock) {
            knownGames[appId]?.let { return it.artwork }
        }
        return SteamArtworkUrls(
            coverCandidates = listOf(
                "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/header.jpg",
                "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/$appId/header.jpg",
                "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/library_600x900_2x.jpg",
            ),
            heroCandidates = listOf(
                "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/library_hero.jpg",
                "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/$appId/library_hero.jpg",
            ),
            iconCandidates = listOf(
                "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/header.jpg",
            ),
            logoCandidates = listOf(
                "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/$appId/logo.png",
                "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/$appId/logo.png",
            ),
        )
    }

    private fun hydrateEntitlements(
        session: ActiveSteamSession,
        force: Boolean,
    ): Triple<Map<Int, OwnedGameHint>, Set<Int>, Set<Int>> {
        val acct = session.credentials.accountName
        synchronized(lock) {
            if (!force && entitlementsHydratedForAccount == acct) {
                return Triple(ownedHintsByApp, ownedAppIds, ownedDepotIds)
            }
        }
        val hints = fetchOwnedGamesHints(session)
        val (pkgApps, pkgDepots) = fetchPackageEntitlements(session)
        val allOwnedApps = LinkedHashSet<Int>().apply {
            addAll(hints.keys)
            addAll(pkgApps)
        }
        synchronized(lock) {
            ownedAppIds = allOwnedApps
            ownedDepotIds = pkgDepots
            ownedHintsByApp = hints
            entitlementsHydratedForAccount = acct
        }
        return Triple(hints, allOwnedApps, pkgDepots)
    }

    private fun hydrateSteamPlayCompat(session: ActiveSteamSession) {
        val compatId = SteamPlayCompatParser.STEAMPLAY_MANIFEST_APP_ID
        val now = System.currentTimeMillis()
        val needsFetch = synchronized(lock) {
            steamPlayCompatByApp.isEmpty() || (now - steamPlayCompatFetchedAtMs >= STEAMPLAY_COMPAT_TTL_MS)
        }
        if (!needsFetch) return
        hydrateFromDiskCache(listOf(compatId))
        val shouldRefreshRemote = synchronized(lock) {
            !rawAppInfo.containsKey(compatId) || (now - steamPlayCompatFetchedAtMs >= STEAMPLAY_COMPAT_TTL_MS)
        }
        if (shouldRefreshRemote && !sessionManager.hasActiveDownloads()) {
            fetchAndCacheAppInfo(session, listOf(compatId))
        }
        val kv = synchronized(lock) { rawAppInfo[compatId]?.second } ?: return
        val parsed = SteamPlayCompatParser.parseManifest(kv)
        synchronized(lock) {
            steamPlayCompatByApp = parsed
            steamPlayCompatFetchedAtMs = System.currentTimeMillis()
        }
    }

    private fun hydrateFromDiskCache(appIds: Collection<Int>) {
        val cache = picsCache ?: return
        val toLoad = synchronized(lock) { appIds.filter { !rawAppInfo.containsKey(it) } }
        if (toLoad.isEmpty()) return
        val loaded = LinkedHashMap<Int, Pair<Int, KeyValue>>()
        for (id in toLoad) {
            cache.get(id)?.let { loaded[id] = it }
        }
        if (loaded.isNotEmpty()) {
            synchronized(lock) {
                for ((id, pair) in loaded) {
                    rawAppInfo.putIfAbsent(id, pair)
                }
            }
        }
    }

    private fun mapStoreHits(hits: List<StoreItemHit>): List<SteamGameRecord> = synchronized(lock) {
        hits.map { hit ->
            val ownedExisting = knownGames[hit.appId]?.takeIf { it.owned }
            if (ownedExisting != null) {
                ownedExisting
            } else {
                val isOwned = hit.appId in ownedAppIds
                val fallbackArt = SteamArtworkUrls(
                    coverCandidates = listOfNotNull(
                        hit.coverUrl,
                        "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${hit.appId}/header.jpg",
                    ),
                    heroCandidates = listOf(
                        "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${hit.appId}/library_hero.jpg",
                        "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/${hit.appId}/library_hero.jpg",
                    ),
                    iconCandidates = listOfNotNull(
                        hit.coverUrl,
                        "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${hit.appId}/header.jpg",
                    ),
                    logoCandidates = listOf(
                        "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps/${hit.appId}/logo.png",
                        "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/${hit.appId}/logo.png",
                    ),
                )
                val record = SteamGameRecord(
                    appId = hit.appId,
                    title = hit.title,
                    developer = null,
                    publisher = null,
                    summary = null,
                    changeNumber = 0,
                    owned = isOwned,
                    isFreeToPlay = hit.isFree,
                    priceDisplay = hit.priceDisplay,
                    hasWindowsSupport = hit.windowsSupported,
                    unsupportedAntiCheat = null,
                    branches = emptyList(),
                    launchEntries = emptyList(),
                    artwork = fallbackArt,
                )
                knownGames.putIfAbsent(hit.appId, record)
                record
            }
        }
    }

    private fun fetchOwnedGamesHints(session: ActiveSteamSession): Map<Int, OwnedGameHint> {
        val steamId = session.credentials.steamId64
        if (steamId <= 0L) return emptyMap()
        return try {
            val req = CPlayer_GetOwnedGames_Request.newBuilder()
                .setSteamid(steamId)
                .setIncludeAppinfo(true)
                .setIncludePlayedFreeGames(true)
                .setIncludeFreeSub(true)
                .setSkipUnvettedApps(false)
                .build()
            val job = session.playerService.getOwnedGames(req)
            job.timeout = PICS_TIMEOUT_MS
            val resp = job.toFuture().get(PICS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (resp.result != EResult.OK) return emptyMap()
            val out = LinkedHashMap<Int, OwnedGameHint>()
            for (g in resp.body.gamesList) {
                val id = g.appid
                if (id <= 0) continue
                out[id] = OwnedGameHint(
                    appId = id,
                    name = g.name.orEmpty(),
                    iconHash = g.imgIconUrl.takeIf { it.isNotBlank() },
                    playtimeMinutes = g.playtimeForever,
                    lastPlayedEpochSec = g.rtimeLastPlayed.toLong() and 0xFFFFFFFFL,
                )
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "Player.GetOwnedGames fallback to LicenseList: ${e.message}")
            emptyMap()
        }
    }

    private fun fetchPackageEntitlements(session: ActiveSteamSession): Pair<Set<Int>, Set<Int>> {
        val licenses = sessionManager.currentLicenses()
        if (licenses.isEmpty()) return emptySet<Int>() to emptySet()
        val allApps = LinkedHashSet<Int>()
        val allDepots = LinkedHashSet<Int>()

        for (batch in licenses.chunked(PICS_BATCH_SIZE)) {
            if (sessionManager.hasActiveDownloads()) break
            try {
                val pkgRequests = batch.map { PICSRequest(it.packageID, it.accessToken) }
                val job = session.steamApps.picsGetProductInfo(emptyList(), pkgRequests, false)
                job.timeout = PICS_TIMEOUT_MS
                val resultSet = job.toFuture().get(PICS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                for (cb in resultSet.results) {
                    for (pkgInfo in cb.packages.values) {
                        val (apps, depots) = SteamAppInfoParser.parsePackageEntitlements(pkgInfo.keyValues)
                        allApps.addAll(apps)
                        allDepots.addAll(depots)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Package PICS batch failed: ${e.message}")
            }
        }
        return allApps to allDepots
    }

    private fun invalidateStaleAppInfo(
        session: ActiveSteamSession,
        targetApps: Collection<Int>,
        forceRefresh: Boolean,
    ) {
        if (targetApps.isEmpty() || sessionManager.hasActiveDownloads()) return
        val since = synchronized(lock) {
            val memMax = rawAppInfo.values.maxOfOrNull { it.first } ?: 0
            maxOf(memMax, picsCache?.lastChangeNumber() ?: 0)
        }
        if (since <= 0 && !forceRefresh) return
        val cb = try {
            val job = session.steamApps.picsGetChangesSince(since, true, false)
            job.timeout = PICS_TIMEOUT_MS
            job.toFuture().get(PICS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "picsGetChangesSince($since) failed: ${e.message}")
            return
        }
        if (cb.currentChangeNumber > since) {
            picsCache?.setLastChangeNumber(cb.currentChangeNumber)
        }
        val stale = LinkedHashSet<Int>()
        if (cb.isRequiresFullUpdate || cb.isRequiresFullAppUpdate) {
            if (forceRefresh) stale.addAll(targetApps)
        } else if (cb.appChanges.isNotEmpty()) {
            synchronized(lock) {
                for (appId in targetApps) {
                    val change = cb.appChanges[appId] ?: continue
                    val cachedCn = rawAppInfo[appId]?.first ?: -1
                    if (change.changeNumber > cachedCn) stale += appId
                }
            }
        }
        if (stale.isNotEmpty()) {
            synchronized(lock) {
                for (id in stale) {
                    rawAppInfo.remove(id)
                    gameFetchedAtMs.remove(id)
                }
            }
            picsCache?.removeAll(stale)
        }
    }

    private fun fetchAndCacheAppInfo(session: ActiveSteamSession, appIds: List<Int>) {
        val newlyFetched = LinkedHashMap<Int, Pair<Int, KeyValue>>()
        for (batch in appIds.distinct().chunked(PICS_BATCH_SIZE)) {
            try {
                val tokenJob = session.steamApps.picsGetAccessTokens(batch, emptyList())
                tokenJob.timeout = PICS_TIMEOUT_MS
                val tokens = runCatching {
                    tokenJob.toFuture().get(PICS_TIMEOUT_MS, TimeUnit.MILLISECONDS).appTokens
                }.getOrDefault(emptyMap())

                val requests = batch.map { id -> PICSRequest(id, tokens[id] ?: 0L) }
                val infoJob = session.steamApps.picsGetProductInfo(requests, emptyList(), false)
                infoJob.timeout = PICS_TIMEOUT_MS
                val resultSet = infoJob.toFuture().get(PICS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                synchronized(lock) {
                    val fetchedNow = System.currentTimeMillis()
                    for (cb in resultSet.results) {
                        for ((id, info) in cb.apps) {
                            val pair = info.changeNumber to info.keyValues
                            rawAppInfo[id] = pair
                            newlyFetched[id] = pair
                            gameFetchedAtMs[id] = fetchedNow
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "App PICS batch (${batch.size} apps) failed: ${e.message}")
            }
        }
        if (newlyFetched.isNotEmpty()) {
            picsCache?.putAll(newlyFetched)
        }
    }

    companion object {
        private const val TAG = "SteamCatalog"
        const val FEED_RECENTLY_PLAYED = "recently_played"
        const val FEED_TOP_SELLERS = "top_sellers"
        const val FEED_NEW_RELEASES = "new_releases"
        const val FEED_FREE_TO_PLAY = "free_to_play"

        private const val PICS_BATCH_SIZE = 25
        private const val PICS_TIMEOUT_MS = 45_000L
        private const val LIBRARY_TTL_MS = 120_000L
        private const val GAME_DETAIL_TTL_MS = 120_000L
        private const val STEAMPLAY_COMPAT_TTL_MS = 24L * 60L * 60L * 1000L
    }
}
