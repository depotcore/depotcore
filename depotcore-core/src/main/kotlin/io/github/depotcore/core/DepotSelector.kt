package io.github.depotcore.core

import java.util.Locale

/**
 * Account-free depot architecture and language selector shared across `:depotcore-steam` and
 * external `:depotcore-core` consumers (such as anonymous sources).
 *
 * Selection runs independently per logical group (`dlcAppId == null` for base game depots, and
 * once per distinct `dlcAppId` for DLC depots) so a base game's localized pack never strips a
 * single-language DLC depot (and vice versa).
 */
object DepotSelector {
    /**
     * Filters [depots] by mutually exclusive OS architecture and Steam language fallback chain.
     *
     * - Neutral depots (`osArch == null` / `language == null`) are always preserved.
     * - Within each `(dlcAppId)` group, when [preferredArch] is present, conflicting arches are dropped.
     * - Within each `(dlcAppId)` group, language-tagged depots pick the highest-priority language
     *   available from [languageFallbackChain] (falling back to the group's first available language
     *   if none of the preferred/English languages exist, preventing single-language content loss).
     */
    fun filter(
        depots: List<SteamDepotSpec>,
        preferredLanguage: String = "english",
        preferredArch: String = "64",
    ): List<SteamDepotSpec> {
        if (depots.isEmpty()) return emptyList()
        val normLang = preferredLanguage.trim().lowercase(Locale.ROOT).ifEmpty { "english" }
        val normArch = preferredArch.trim()
        val fallbackChain = languageFallbackChain(normLang)

        val groups = LinkedHashMap<Int?, MutableList<SteamDepotSpec>>()
        for (depot in depots) {
            groups.getOrPut(depot.dlcAppId) { ArrayList() }.add(depot)
        }

        val result = ArrayList<SteamDepotSpec>(depots.size)
        for (group in groups.values) {
            val archFiltered = filterGroupByArch(group, normArch)
            result.addAll(filterGroupByLanguage(archFiltered, fallbackChain))
        }
        return result
    }

    /** Returns the ordered Steam language fallback chain for [preferredLanguage]. */
    fun languageFallbackChain(preferredLanguage: String): List<String> {
        val norm = preferredLanguage.trim().lowercase(Locale.ROOT).ifEmpty { "english" }
        val chain = ArrayList<String>(3)
        chain += norm
        when (norm) {
            "tchinese" -> chain += "schinese"
            "latam" -> chain += "spanish"
            "brazilian" -> chain += "portuguese"
        }
        if ("english" !in chain) chain += "english"
        return chain
    }

    private fun filterGroupByArch(group: List<SteamDepotSpec>, preferredArch: String): List<SteamDepotSpec> {
        if (preferredArch.isEmpty() || group.none { it.osArch == preferredArch }) return group
        return group.filter { it.osArch == null || it.osArch == preferredArch }
    }

    private fun filterGroupByLanguage(group: List<SteamDepotSpec>, fallbackChain: List<String>): List<SteamDepotSpec> {
        val availableLanguages = group.mapNotNullTo(LinkedHashSet()) {
            it.language?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
        }
        if (availableLanguages.isEmpty()) return group

        val chosen = fallbackChain.firstOrNull { it in availableLanguages }
            ?: availableLanguages.first()

        return group.filter { depot ->
            val lang = depot.language?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            lang == null || lang == chosen
        }
    }
}
