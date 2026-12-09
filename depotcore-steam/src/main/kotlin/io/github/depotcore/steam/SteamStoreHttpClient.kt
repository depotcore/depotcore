package io.github.depotcore.steam

import io.github.depotcore.core.SteamStoreSearch
import io.github.depotcore.core.StoreItemHit
import io.github.depotcore.core.StoreSearchLocale
import io.github.depotcore.core.StoreSearchPage
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight HTTPS client for Steam Store search/featured feeds and artwork streaming.
 *
 * Uses local TTL caching to respect Steam's public storefront rate limits (~200 req/5 min)
 * and enforces short 7.5s sync timeouts.
 */
class SteamStoreHttpClient(private val storeBaseUrl: String = DEFAULT_STORE_BASE_URL) {
    private data class CachedList(val fetchedAtMs: Long, val items: List<StoreItemHit>)
    private data class CachedSearchPage(val fetchedAtMs: Long, val page: StoreSearchPage)

    private val searchCache = ConcurrentHashMap<String, CachedList>()
    private val searchPageCache = ConcurrentHashMap<String, CachedSearchPage>()
    private val feedCache = ConcurrentHashMap<String, CachedList>()

    /**
     * Searches the Steam Store with localized `(l, cc)` resolution and true server-side pagination
     * via `/search/results/?...&category1=998&infinite=1`, falling back to `/api/storesearch/` on
     * page 0 if the infinite endpoint is unavailable.
     */
    fun searchStorePage(
        query: String,
        localeTag: String? = null,
        start: Int = 0,
        count: Int = SteamStoreSearch.DEFAULT_PAGE_SIZE,
    ): StoreSearchPage {
        val clean = query.trim()
        if (clean.isEmpty()) return StoreSearchPage(emptyList(), totalCount = 0, nextStart = null)
        val locale = SteamStoreSearch.resolveLocale(clean, localeTag)
        val safeStart = start.coerceAtLeast(0)
        val cacheKey = "${clean.lowercase(Locale.ROOT)}|${locale.language}|${locale.countryCode}|$safeStart"
        val now = System.currentTimeMillis()
        searchPageCache[cacheKey]?.takeIf { now - it.fetchedAtMs < SEARCH_CACHE_TTL_MS }?.let { return it.page }

        val url = SteamStoreSearch.buildInfiniteSearchUrl(
            storeBaseUrl = storeBaseUrl,
            query = clean,
            start = safeStart,
            count = count,
            locale = locale,
        )
        val body = httpGetString(url)
        val parsed = body?.let { SteamStoreSearch.parseInfiniteSearchJson(it, requestedStart = safeStart) }
        if (parsed != null) {
            searchPageCache[cacheKey] = CachedSearchPage(now, parsed)
            return parsed
        }
        if (safeStart == 0) {
            val fallback = searchStore(clean, language = locale.language, countryCode = locale.countryCode)
            val page = StoreSearchPage(items = fallback, totalCount = fallback.size, nextStart = null)
            searchPageCache[cacheKey] = CachedSearchPage(now, page)
            return page
        }
        return StoreSearchPage(emptyList(), totalCount = safeStart, nextStart = null)
    }

    fun searchStore(query: String, language: String = "english", countryCode: String = "US"): List<StoreItemHit> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val cacheKey = "${clean.lowercase(Locale.ROOT)}|$language|$countryCode"
        val now = System.currentTimeMillis()
        searchCache[cacheKey]?.takeIf { now - it.fetchedAtMs < SEARCH_CACHE_TTL_MS }?.let { return it.items }

        val encoded = URLEncoder.encode(clean, "UTF-8")
        val url = "$storeBaseUrl/api/storesearch/?term=$encoded&l=$language&cc=$countryCode"
        val body = httpGetString(url) ?: return emptyList()
        val items = parseStoreSearchJson(body)
        searchCache[cacheKey] = CachedList(now, items)
        return items
    }

    fun fetchFeaturedFeed(
        feedId: String,
        language: String = "english",
        countryCode: String = "US",
    ): List<StoreItemHit> {
        val cacheKey = "$feedId|$language|$countryCode"
        val now = System.currentTimeMillis()
        feedCache[cacheKey]?.takeIf { now - it.fetchedAtMs < FEED_CACHE_TTL_MS }?.let { return it.items }

        val items = when (feedId) {
            "top_sellers", "new_releases" -> {
                val url = "$storeBaseUrl/api/featuredcategories/?l=$language&cc=$countryCode"
                val body = httpGetString(url) ?: return emptyList()
                parseFeaturedCategoriesJson(body, feedId)
            }
            "free_to_play" -> {
                val url = "$storeBaseUrl/api/storesearch/?term=free&l=$language&cc=$countryCode"
                val body = httpGetString(url) ?: return emptyList()
                parseStoreSearchJson(body).filter { it.isFree }
            }
            else -> emptyList()
        }
        if (items.isNotEmpty()) {
            feedCache[cacheKey] = CachedList(now, items)
        }
        return items
    }

    /**
     * Streams the first reachable artwork URL into [out]. Falls back to the next candidate URL on
     * upstream connection/read errors before any bytes are written, and exits cleanly on downstream
     * `IOException` (`EPIPE`) if the reader closes the stream early.
     */
    fun streamArtwork(candidateUrls: List<String>, out: OutputStream): Boolean {
        for (rawUrl in candidateUrls) {
            var conn: HttpURLConnection? = null
            var wroteAny = false
            try {
                conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = SYNC_TIMEOUT_MS
                    readTimeout = SYNC_TIMEOUT_MS
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                if (conn.responseCode != HttpURLConnection.HTTP_OK) continue
                conn.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        try {
                            out.write(buf, 0, n)
                        } catch (_: IOException) {
                            return false
                        }
                        wroteAny = true
                    }
                    if (wroteAny) return true
                }
            } catch (_: IOException) {
                if (wroteAny) return false
            } finally {
                conn?.disconnect()
            }
        }
        return false
    }

    private fun httpGetString(rawUrl: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = SYNC_TIMEOUT_MS
                readTimeout = SYNC_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: IOException) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        const val DEFAULT_STORE_BASE_URL = "https://store.steampowered.com"
        const val SYNC_TIMEOUT_MS = 7_500
        private const val SEARCH_CACHE_TTL_MS = 5 * 60_000L
        private const val FEED_CACHE_TTL_MS = 10 * 60_000L
        private const val USER_AGENT = "DepotCore/0.1"

        internal fun parseStoreSearchJson(raw: String): List<StoreItemHit> {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
            val arr = root.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<StoreItemHit>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val appId = obj.optInt("id", 0)
                val name = obj.optString("name", "").trim()
                if (appId <= 0 || name.isEmpty()) continue
                val platforms = obj.optJSONObject("platforms")
                val windows = platforms?.optBoolean("windows", true) ?: true
                val priceObj = obj.optJSONObject("price")
                val finalCents = priceObj?.optInt("final", 0) ?: 0
                val currency = priceObj?.optString("currency", "USD").orEmpty()
                val isFree = priceObj == null || finalCents == 0
                val priceDisplay = if (isFree) {
                    null
                } else {
                    String.format(Locale.US, "%s %.2f", currency, finalCents / 100.0)
                }
                val img = obj.optString("tiny_image", "").takeIf { it.startsWith("http") }
                out += StoreItemHit(
                    appId = appId,
                    title = name,
                    priceDisplay = priceDisplay,
                    isFree = isFree,
                    coverUrl = img,
                    windowsSupported = windows,
                )
            }
            return out
        }

        internal fun parseFeaturedCategoriesJson(raw: String, categoryKey: String): List<StoreItemHit> {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
            val section = root.optJSONObject(categoryKey) ?: return emptyList()
            val arr = section.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<StoreItemHit>(arr.length())
            val seen = HashSet<Int>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val appId = obj.optInt("id", 0)
                val name = obj.optString("name", "").trim()
                if (appId <= 0 || name.isEmpty() || !seen.add(appId)) continue
                val windows = obj.optBoolean("windows_available", true)
                val finalPrice = obj.optInt("final_price", 0)
                val currency = obj.optString("currency", "USD")
                val isFree = finalPrice == 0
                val priceDisplay = if (isFree) {
                    null
                } else {
                    String.format(Locale.US, "%s %.2f", currency, finalPrice / 100.0)
                }
                val cover = obj.optString("large_capsule_image", "").takeIf { it.startsWith("http") }
                    ?: obj.optString("header_image", "").takeIf { it.startsWith("http") }
                out += StoreItemHit(
                    appId = appId,
                    title = name,
                    priceDisplay = priceDisplay,
                    isFree = isFree,
                    coverUrl = cover,
                    windowsSupported = windows,
                )
            }
            return out
        }
    }
}
