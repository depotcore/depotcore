package io.github.depotcore.core

import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/** Steam Store `(language, countryCode)` pair used for localized storefront search & feeds. */
data class StoreSearchLocale(val language: String, val countryCode: String)

/** One page of Steam Store search results with server-side pagination cursor (`nextStart`). */
data class StoreSearchPage(val items: List<StoreItemHit>, val totalCount: Int, val nextStart: Int?)

/**
 * Pure Kotlin helpers for localized, paginated Steam Store search shared across `:depotcore-steam`
 * and anonymous `:depotcore-core` consumers (such as Vapor).
 *
 * Uses Steam's public unauthenticated storefront infinite-search endpoint
 * (`/search/results/?query&start=...&category1=998&infinite=1`) with automatic `(l, cc)` resolution
 * from host locale and query script (so CJK queries work even on an English device).
 */
object SteamStoreSearch {
    const val DEFAULT_PAGE_SIZE = 25

    private val ROW_REGEX = Regex(
        """<a\b[^>]*class="[^"]*search_result_row[^"]*"[^>]*>.*?</a>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val APPID_REGEX = Regex("""data-ds-appid="(\d+)"""")
    private val TITLE_REGEX = Regex("""<span\s+class="title">(.*?)</span>""", RegexOption.DOT_MATCHES_ALL)
    private val IMG_REGEX = Regex("""<img\b[^>]*src="(https?://[^"]+)"""", RegexOption.IGNORE_CASE)
    private val PLATFORMS_BLOCK_REGEX = Regex(
        """<div\s+class="search_platforms"[^>]*>(.*?)</div>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val PRICE_FINAL_ATTR_REGEX = Regex("""data-price-final="(\d+)"""")
    private val FINAL_PRICE_DIV_REGEX = Regex(
        """<div\s+class="discount_final_price([^"]*)"[^>]*>(.*?)</div>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")

    /**
     * Resolves Steam Store `(l, cc)` parameters from [localeTag] and [query].
     *
     * Steam's storefront search requires matching `cc` (not just `l`) to index CJK localized game
     * titles. When the host locale is English/neutral, CJK characters in [query] automatically
     * promote `(l, cc)` to the matching storefront region so queries like `"戴森球"` succeed.
     */
    fun resolveLocale(query: String, localeTag: String?): StoreSearchLocale {
        val norm = localeTag?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT).orEmpty()
        val lang = SteamLaunchResolver.steamLanguageForLocale(localeTag)
        var country = countryFromLocale(norm, lang)
        var resolvedLang = lang

        if (resolvedLang == "english" && query.isNotBlank()) {
            when {
                containsHangul(query) -> {
                    resolvedLang = "koreana"
                    country = "KR"
                }
                containsKana(query) -> {
                    resolvedLang = "japanese"
                    country = "JP"
                }
                containsCjkIdeograph(query) -> {
                    resolvedLang = "schinese"
                    country = "CN"
                }
            }
        }
        return StoreSearchLocale(language = resolvedLang, countryCode = country)
    }

    /** Builds the public unauthenticated Steam Store infinite-search URL (`category1=998` = games). */
    fun buildInfiniteSearchUrl(
        storeBaseUrl: String,
        query: String,
        start: Int = 0,
        count: Int = DEFAULT_PAGE_SIZE,
        locale: StoreSearchLocale,
    ): String {
        val base = storeBaseUrl.trimEnd('/')
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val safeStart = start.coerceAtLeast(0)
        val safeCount = count.coerceIn(1, 50)
        return "$base/search/results/?query&start=$safeStart&count=$safeCount" +
            "&term=$encoded&l=${locale.language}&cc=${locale.countryCode}&category1=998&infinite=1"
    }

    /**
     * Parses the JSON payload returned by `/search/results/?...&infinite=1`.
     * Returns `null` when the payload is malformed or reports `success != 1` so callers can fall
     * back to `/api/storesearch/`.
     */
    fun parseInfiniteSearchJson(raw: String, requestedStart: Int = 0): StoreSearchPage? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (root.optInt("success", 0) != 1) return null
        val totalCount = root.optInt("total_count", 0).coerceAtLeast(0)
        val html = root.optString("results_html", "")
        if (html.isBlank()) {
            return StoreSearchPage(items = emptyList(), totalCount = totalCount, nextStart = null)
        }

        val items = ArrayList<StoreItemHit>()
        val seenAppIds = HashSet<Int>()
        var rawRowCount = 0
        for (match in ROW_REGEX.findAll(html)) {
            rawRowCount++
            val row = match.value
            val appId = APPID_REGEX.find(row)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: continue
            if (appId <= 0 || !seenAppIds.add(appId)) continue

            val rawTitle = TITLE_REGEX.find(row)?.groupValues?.getOrNull(1)?.let(::stripTagsAndUnescape).orEmpty()
            if (rawTitle.isEmpty()) continue

            val platformsHtml = PLATFORMS_BLOCK_REGEX.find(row)?.groupValues?.getOrNull(1)
            val windowsSupported = platformsHtml == null ||
                platformsHtml.contains("platform_img win", ignoreCase = true) ||
                !platformsHtml.contains("platform_img", ignoreCase = true)

            val priceFinalCents = PRICE_FINAL_ATTR_REGEX.find(row)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val priceDiv = FINAL_PRICE_DIV_REGEX.find(row)
            val priceClasses = priceDiv?.groupValues?.getOrNull(1).orEmpty().lowercase(Locale.ROOT)
            val priceText = priceDiv?.groupValues?.getOrNull(2)?.let(::stripTagsAndUnescape).orEmpty()

            val isFree = "free" in priceClasses ||
                (priceFinalCents == 0 && priceText.isNotEmpty())
            val priceDisplay = when {
                isFree -> null
                priceText.isNotEmpty() -> priceText
                else -> null
            }

            val coverUrl = IMG_REGEX.find(row)?.groupValues?.getOrNull(1)
            items += StoreItemHit(
                appId = appId,
                title = rawTitle,
                priceDisplay = priceDisplay,
                isFree = isFree,
                coverUrl = coverUrl,
                windowsSupported = windowsSupported,
            )
        }

        val safeStart = requestedStart.coerceAtLeast(0)
        val nextStart = if (rawRowCount > 0 && safeStart + rawRowCount < totalCount) {
            safeStart + rawRowCount
        } else {
            null
        }
        return StoreSearchPage(items = items, totalCount = totalCount, nextStart = nextStart)
    }

    private fun countryFromLocale(normLocale: String, steamLang: String): String {
        val parts = normLocale.split('-').filter { it.isNotEmpty() }
        // Use explicit 2-letter ISO-3166 region subtag when present (e.g. zh-CN -> CN, zh-HK -> HK).
        val region = parts.drop(1).firstOrNull { it.length == 2 && it.all { c -> c in 'a'..'z' } }
        if (region != null) return region.uppercase(Locale.ROOT)
        return when (steamLang) {
            "schinese" -> "CN"
            "tchinese" -> "TW"
            "japanese" -> "JP"
            "koreana" -> "KR"
            "russian" -> "RU"
            "german" -> "DE"
            "french" -> "FR"
            "latam" -> "MX"
            "spanish" -> "ES"
            "brazilian" -> "BR"
            "portuguese" -> "PT"
            "italian" -> "IT"
            "polish" -> "PL"
            "ukrainian" -> "UA"
            "turkish" -> "TR"
            "thai" -> "TH"
            "vietnamese" -> "VN"
            "dutch" -> "NL"
            "swedish" -> "SE"
            "czech" -> "CZ"
            "hungarian" -> "HU"
            "danish" -> "DK"
            "finnish" -> "FI"
            "norwegian" -> "NO"
            "romanian" -> "RO"
            "greek" -> "GR"
            "bulgarian" -> "BG"
            "indonesian" -> "ID"
            else -> "US"
        }
    }

    private fun containsHangul(s: String): Boolean = s.any { ch ->
        ch in '\uAC00'..'\uD7AF' || ch in '\u1100'..'\u11FF'
    }

    private fun containsKana(s: String): Boolean = s.any { ch ->
        ch in '\u3040'..'\u30FF'
    }

    private fun containsCjkIdeograph(s: String): Boolean = s.any { ch ->
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'
    }

    private fun stripTagsAndUnescape(raw: String): String {
        val noTags = HTML_TAG_REGEX.replace(raw, "")
        return noTags
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .trim()
    }
}
