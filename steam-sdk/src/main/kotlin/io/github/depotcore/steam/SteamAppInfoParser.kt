package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.KeyValue
import java.util.Locale

/**
 * Pure Kotlin parser for Steam PICS AppInfo VDF (`KeyValue`) trees.
 *
 * Implements community best practices from SteamKit2 / DepotDownloader / Pluvia:
 * - Filters `common.type` to playable `"game"` / `"demo"` entries.
 * - Filters mutually exclusive `osarch` depots (`"64"` preferred over `"32"`, falling back to `"32"`
 *   when a title only ships 32-bit depots) so 32-bit and 64-bit binaries never overwrite each other.
 * - Handles `depotfromapp` references, skips `sharedinstall` / `systemdefined` redistributables, and
 *   strictly checks both `depot.dlcappid` and `extended.listofdlc` against account entitlements.
 * - Resolves localized hashed artwork from `common.library_assets_full` before legacy CDN fallbacks.
 */
object SteamAppInfoParser {
    private const val FASTLY_ASSETS = "https://shared.fastly.steamstatic.com/store_item_assets/steam/apps"
    private const val AKAMAI_ASSETS = "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps"
    private const val COMMUNITY_ICONS = "https://shared.fastly.steamstatic.com/steamcommunity/public/images/apps"

    private val NON_DEPOT_KEYS = setOf(
        "branches",
        "baselanguages",
        "overridescddb",
        "workshopdepot",
        "hasdepotsindlc",
        "privatebranches",
        "depotdeltapatches",
    )

    fun isPlayableAppType(type: String?): Boolean {
        val norm = type?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return norm == "game" || norm == "demo"
    }

    fun parseAppInfo(
        appId: Int,
        changeNumber: Int,
        root: KeyValue,
        ownedAppIds: Set<Int>,
        ownedDepotIds: Set<Int>,
        preferredLanguage: String = "english",
        preferredArch: String = "64",
        enforceDlcOwnership: Boolean = true,
        externalDepotsByApp: Map<Int, KeyValue> = emptyMap(),
        fallbackTitle: String? = null,
        fallbackIconHash: String? = null,
        lastPlayedEpochSec: Long = 0L,
        playtimeMinutes: Int = 0,
    ): SteamGameRecord? {
        val common = root["common"]
        val type = common["type"].asString()
        if (type != null && !isPlayableAppType(type)) return null

        val title = common["name"].asString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null

        val developer = common["developer"].asString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extractAssociation(common, "developer")
        val publisher = common["publisher"].asString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extractAssociation(common, "publisher")

        val osListRaw = common["oslist"].asString()?.lowercase(Locale.ROOT).orEmpty()
        val commonSaysWindows = osListRaw.isEmpty() || osListRaw.contains("windows")

        val extended = root["extended"]
        val isFree = extended["isfreeapp"].asBoolean(false) || common["isfreeapp"].asBoolean(false)
        val dlcSet = parseDlcList(extended["listofdlc"].asString())
        val antiCheat = detectUnsupportedAntiCheat(common, extended)

        val depotsNode = root["depots"]
        val referencedApps = collectDepotFromApps(depotsNode)
        val branches = parseBranches(
            appId = appId,
            depotsNode = depotsNode,
            dlcSet = dlcSet,
            ownedAppIds = ownedAppIds,
            ownedDepotIds = ownedDepotIds,
            preferredLanguage = preferredLanguage.lowercase(Locale.ROOT),
            preferredArch = preferredArch.trim(),
            enforceDlcOwnership = enforceDlcOwnership,
            externalDepotsByApp = externalDepotsByApp,
        )

        val hasWindows = commonSaysWindows && branches.isNotEmpty()
        val launchEntries = parseLaunchEntries(root["config"]["launch"], ownedAppIds)
        val artwork = parseArtworkUrls(
            appId = appId,
            common = common,
            preferredLanguage = preferredLanguage.lowercase(Locale.ROOT),
            fallbackIconHash = fallbackIconHash,
        )

        val owned = ownedAppIds.contains(appId) || branches.any { br ->
            br.depots.any { ownedDepotIds.contains(it.depotId) }
        }

        return SteamGameRecord(
            appId = appId,
            title = title,
            developer = developer,
            publisher = publisher,
            summary = null,
            changeNumber = changeNumber,
            owned = owned,
            isFreeToPlay = isFree,
            priceDisplay = null,
            hasWindowsSupport = hasWindows,
            unsupportedAntiCheat = antiCheat,
            branches = branches,
            launchEntries = launchEntries,
            artwork = artwork,
            depotFromApps = referencedApps,
            lastPlayedEpochSec = lastPlayedEpochSec,
            playtimeMinutes = playtimeMinutes,
        )
    }

    /** Extracts referenced parent app IDs from `depotfromapp` entries for cycle-safe resolution. */
    fun collectDepotFromApps(depotsNode: KeyValue): Set<Int> {
        if (depotsNode === KeyValue.INVALID) return emptySet()
        val refs = LinkedHashSet<Int>()
        for (child in depotsNode.children) {
            val name = child.name ?: continue
            if (name in NON_DEPOT_KEYS) continue
            if (name.toIntOrNull() == null) continue
            val fromApp = child["depotfromapp"].asInteger(0)
            if (fromApp > 0) refs += fromApp
        }
        return refs
    }

    /** Extracts owned `appids` and `depotids` from a Steam PICS package `KeyValue`. */
    fun parsePackageEntitlements(packageKv: KeyValue): Pair<Set<Int>, Set<Int>> {
        val appIds = LinkedHashSet<Int>()
        val depotIds = LinkedHashSet<Int>()
        val appsNode = packageKv["appids"]
        if (appsNode !== KeyValue.INVALID) {
            for (c in appsNode.children) {
                val id = c.asInteger(0)
                if (id > 0) appIds += id
            }
        }
        val depotsNode = packageKv["depotids"]
        if (depotsNode !== KeyValue.INVALID) {
            for (c in depotsNode.children) {
                val id = c.asInteger(0)
                if (id > 0) depotIds += id
            }
        }
        return appIds to depotIds
    }

    /** Parses build token (`"b:<build>;<depot>:<manifest>,..."`) into depot->manifest map. */
    fun parseInstalledManifests(installedToken: String?): Map<Int, Long> {
        if (installedToken.isNullOrBlank()) return emptyMap()
        val semicolon = installedToken.indexOf(';')
        if (semicolon < 0 || semicolon + 1 >= installedToken.length) return emptyMap()
        val result = LinkedHashMap<Int, Long>()
        for (entry in installedToken.substring(semicolon + 1).split(',')) {
            val parts = entry.split(':')
            if (parts.size != 2) continue
            val depotId = parts[0].toIntOrNull() ?: continue
            val manifest = parts[1].toLongOrNull() ?: continue
            result[depotId] = manifest
        }
        return result
    }

    /** Maps a BCP-47 locale (e.g. `"zh-CN"`, `"en-US"`) to Steam's depot language key. */
    fun steamLanguageForLocale(localeTag: String?): String {
        val lower = localeTag?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            lower.startsWith("zh-tw") || lower.startsWith("zh-hk") || lower.startsWith("zh-hant") -> "tchinese"
            lower.startsWith("zh") -> "schinese"
            lower.startsWith("ja") -> "japanese"
            lower.startsWith("ko") -> "koreana"
            lower.startsWith("fr") -> "french"
            lower.startsWith("de") -> "german"
            lower.startsWith("es") -> "spanish"
            lower.startsWith("ru") -> "russian"
            lower.startsWith("pt-br") -> "brazilian"
            lower.startsWith("pt") -> "portuguese"
            lower.startsWith("it") -> "italian"
            lower.startsWith("pl") -> "polish"
            else -> "english"
        }
    }

    /** Builds validated [SteamLaunchTarget] list matching existing files inside the installed directory. */
    fun resolveLaunchTargets(
        launchEntries: List<SteamLaunchEntry>,
        gameTitle: String,
        installedFiles: Collection<String>,
        installedDirs: Set<String>,
    ): List<SteamLaunchTarget> {
        val fileByLower = LinkedHashMap<String, String>()
        for (f in installedFiles) {
            fileByLower.putIfAbsent(f.lowercase(Locale.ROOT), f)
        }
        val dirByLower = LinkedHashMap<String, String>()
        for (d in installedDirs) {
            dirByLower.putIfAbsent(d.lowercase(Locale.ROOT), d)
        }

        val matched = ArrayList<SteamLaunchTarget>()
        val seenExe = HashSet<String>()
        for (entry in launchEntries) {
            val actualExe = fileByLower[entry.exeRelPath.lowercase(Locale.ROOT)] ?: continue
            if (!actualExe.endsWith(".exe", ignoreCase = true)) continue
            if (!seenExe.add(actualExe.lowercase(Locale.ROOT))) continue

            val resolvedDir = entry.workingDirRel
                ?.takeIf { it.isNotBlank() }
                ?.let { dirByLower[it.lowercase(Locale.ROOT)] }

            matched += SteamLaunchTarget(
                exeRelPath = actualExe,
                workingDirRel = resolvedDir,
                args = entry.args,
                label = entry.description?.takeIf { it.isNotBlank() } ?: gameTitle,
                primary = matched.isEmpty(),
            )
        }

        if (matched.isNotEmpty()) return matched

        val picked = ExePicker.pick(installedFiles, gameTitle) ?: return emptyList()
        return listOf(
            SteamLaunchTarget(
                exeRelPath = picked,
                workingDirRel = null,
                args = emptyList(),
                label = gameTitle,
                primary = true,
            ),
        )
    }

    private fun parseBranches(
        appId: Int,
        depotsNode: KeyValue,
        dlcSet: Set<Int>,
        ownedAppIds: Set<Int>,
        ownedDepotIds: Set<Int>,
        preferredLanguage: String,
        preferredArch: String,
        enforceDlcOwnership: Boolean,
        externalDepotsByApp: Map<Int, KeyValue>,
    ): List<SteamBranchSpec> {
        if (depotsNode === KeyValue.INVALID) return emptyList()

        val branchesNode = depotsNode["branches"]
        val candidateBranchNames = LinkedHashSet<String>()
        val branchMeta = LinkedHashMap<String, KeyValue>()
        if (branchesNode !== KeyValue.INVALID) {
            for (b in branchesNode.children) {
                val bName = b.name?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                if (b["pwdrequired"].asBoolean(false)) continue
                candidateBranchNames += bName
                branchMeta[bName] = b
            }
        }
        if ("public" !in candidateBranchNames) {
            candidateBranchNames.add("public")
        }

        val orderedNames = candidateBranchNames.sortedWith(
            compareByDescending<String> { it == "public" }.thenBy { it },
        )

        val result = ArrayList<SteamBranchSpec>()
        for (branchName in orderedNames) {
            val depots = collectDepotsForBranch(
                appId = appId,
                branchName = branchName,
                depotsNode = depotsNode,
                dlcSet = dlcSet,
                ownedAppIds = ownedAppIds,
                ownedDepotIds = ownedDepotIds,
                preferredLanguage = preferredLanguage,
                preferredArch = preferredArch,
                enforceDlcOwnership = enforceDlcOwnership,
                externalDepotsByApp = externalDepotsByApp,
                visitedApps = mutableSetOf(appId),
            )
            if (depots.isEmpty()) continue
            val meta = branchMeta[branchName]
            val buildId = meta?.get("buildid")?.asString()?.trim().orEmpty()
            val desc = meta?.get("description")?.asString()?.trim()?.takeIf { it.isNotEmpty() }
            val updated = meta?.get("timeupdated")?.asLong(0L) ?: 0L
            result += SteamBranchSpec(
                name = branchName,
                buildId = buildId.ifBlank { depots.first().manifestGid.toString() },
                description = desc,
                timeUpdated = updated,
                isDefault = false,
                depots = depots,
            )
        }

        if (result.isEmpty()) return emptyList()
        val defaultIdx = result.indexOfFirst { it.name == "public" }.takeIf { it >= 0 } ?: 0
        return result.mapIndexed { idx, spec -> spec.copy(isDefault = idx == defaultIdx) }
    }

    private fun collectDepotsForBranch(
        appId: Int,
        branchName: String,
        depotsNode: KeyValue,
        dlcSet: Set<Int>,
        ownedAppIds: Set<Int>,
        ownedDepotIds: Set<Int>,
        preferredLanguage: String,
        preferredArch: String,
        enforceDlcOwnership: Boolean,
        externalDepotsByApp: Map<Int, KeyValue>,
        visitedApps: MutableSet<Int>,
    ): List<SteamDepotSpec> {
        val depots = ArrayList<SteamDepotSpec>()
        val seenDepotIds = HashSet<Int>()

        for (child in depotsNode.children) {
            val key = child.name ?: continue
            if (key in NON_DEPOT_KEYS) continue
            val depotId = key.toIntOrNull() ?: continue
            if (!seenDepotIds.add(depotId)) continue

            // Skip Steam shared redistributables (VC++/DirectX/etc., e.g. app 228980).
            if (child["sharedinstall"].asBoolean(false)) continue
            if (child["systemdefined"].asBoolean(false)) continue

            val config = child["config"]
            if (config["lowviolence"].asBoolean(false)) continue

            val osList = config["oslist"].asString()?.lowercase(Locale.ROOT).orEmpty()
            if (osList.isNotEmpty() && !osList.contains("windows")) continue

            val lang = config["language"].asString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (lang.isNotEmpty() && lang != preferredLanguage && lang != "english") continue

            // Strictly enforce DLC entitlement via both explicit dlcappid and extended.listofdlc.
            val explicitDlc = child["dlcappid"].asInteger(0).takeIf { it > 0 }
            val implicitDlc = depotId.takeIf { it in dlcSet }
            val dlcId = explicitDlc ?: implicitDlc
            if (dlcId != null && enforceDlcOwnership) {
                val ownsDlc = dlcId in ownedAppIds || depotId in ownedDepotIds
                if (!ownsDlc) continue
            }

            // Handle depotfromapp (depot hosted under another Steam app).
            val fromApp = child["depotfromapp"].asInteger(0)
            var sourceAppId = appId
            var manifestNode = child["manifests"][branchName]
            if (manifestNode === KeyValue.INVALID && branchName != "public") {
                manifestNode = child["manifests"]["public"]
            }
            if (manifestNode === KeyValue.INVALID && fromApp > 0 && visitedApps.add(fromApp)) {
                val extDepots = externalDepotsByApp[fromApp]
                if (extDepots != null && extDepots !== KeyValue.INVALID) {
                    val extDepot = extDepots[depotId.toString()]
                    if (extDepot !== KeyValue.INVALID && !extDepot["sharedinstall"].asBoolean(false)) {
                        sourceAppId = fromApp
                        manifestNode = extDepot["manifests"][branchName]
                        if (manifestNode === KeyValue.INVALID && branchName != "public") {
                            manifestNode = extDepot["manifests"]["public"]
                        }
                    }
                }
            }

            if (manifestNode === KeyValue.INVALID) continue
            val manifestGid = extractManifestGid(manifestNode) ?: continue
            val size = manifestNode["size"].asLong(0L).takeIf { it > 0L }
                ?: child["maxsize"].asLong(0L).coerceAtLeast(0L)
            val download = manifestNode["download"].asLong(0L).coerceAtLeast(0L)

            depots += SteamDepotSpec(
                depotId = depotId,
                sourceAppId = sourceAppId,
                manifestGid = manifestGid,
                sizeBytes = size,
                downloadBytes = download,
                osArch = config["osarch"].asString()?.trim()?.takeIf { it.isNotEmpty() },
                language = lang.takeIf { it.isNotEmpty() },
                dlcAppId = dlcId,
            )
        }

        // 1. Filter mutually exclusive osarch depots: prefer 64-bit when present, fall back to 32-bit
        //    if the title only ships 32-bit depots (prevents 32-bit & 64-bit binaries overwriting each other).
        val archFiltered = if (preferredArch.isNotEmpty() && depots.any { it.osArch == preferredArch }) {
            depots.filter { it.osArch == null || it.osArch == preferredArch }
        } else {
            depots
        }

        // 2. If the app has a depot specifically for preferredLanguage and also an "english" language depot,
        //    avoid downloading duplicate language packs when preferredLanguage != "english".
        if (preferredLanguage != "english" && archFiltered.any { it.language == preferredLanguage }) {
            return archFiltered.filter { it.language == null || it.language == preferredLanguage }
        }
        return archFiltered
    }

    private fun extractManifestGid(manifestNode: KeyValue): Long? {
        val gidStr = manifestNode["gid"].asString()?.trim()
            ?: manifestNode.asString()?.trim()
            ?: return null
        return gidStr.toULongOrNull()?.toLong() ?: gidStr.toLongOrNull()
    }

    private fun parseLaunchEntries(launchNode: KeyValue, ownedAppIds: Set<Int>): List<SteamLaunchEntry> {
        if (launchNode === KeyValue.INVALID) return emptyList()
        val entries = ArrayList<Pair<Int, SteamLaunchEntry>>()
        for (child in launchNode.children) {
            val rawExe = child["executable"].asString()?.trim().orEmpty()
            val cleanExe = sanitizeRelPath(rawExe) ?: continue
            if (!cleanExe.endsWith(".exe", ignoreCase = true)) continue

            val cfg = child["config"]
            val osList = cfg["oslist"].asString()?.lowercase(Locale.ROOT).orEmpty()
            if (osList.isNotEmpty() && !osList.contains("windows")) continue

            val ownsDlc = cfg["ownsdlc"].asInteger(0)
            if (ownsDlc > 0 && ownedAppIds.isNotEmpty() && ownsDlc !in ownedAppIds) continue

            val type = child["type"].asString()?.trim()?.lowercase(Locale.ROOT)
            val osArch = cfg["osarch"].asString()?.trim()
            val workingDir = child["workingdir"].asString()?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeRelPath)
            val args = splitArgs(child["arguments"].asString().orEmpty())
            val desc = child["description"].asString()?.trim()?.takeIf { it.isNotEmpty() }

            val priority = launchRank(type, osArch)
            entries += priority to SteamLaunchEntry(
                exeRelPath = cleanExe,
                workingDirRel = workingDir,
                args = args,
                description = desc,
                type = type,
                osArch = osArch,
            )
        }
        return entries.sortedBy { it.first }.map { it.second }
    }

    private fun launchRank(type: String?, osArch: String?): Int {
        val typeScore = when (type) {
            null, "", "default" -> 0
            "none" -> 1
            "option1" -> 2
            "option2" -> 3
            "config" -> 5
            "editor", "server", "vr", "othervr", "openxr" -> 10
            else -> 4
        }
        val archScore = when (osArch) {
            "64" -> 0
            null, "" -> 1
            "32" -> 2
            else -> 3
        }
        return typeScore * 10 + archScore
    }

    private fun parseArtworkUrls(
        appId: Int,
        common: KeyValue,
        preferredLanguage: String,
        fallbackIconHash: String?,
    ): SteamArtworkUrls {
        val assetsFull = common["library_assets_full"]
        val coverCandidates = LinkedHashSet<String>()
        val heroCandidates = LinkedHashSet<String>()
        val iconCandidates = LinkedHashSet<String>()

        extractAssetPath(assetsFull["library_header"], preferredLanguage)?.let { rel ->
            coverCandidates += "$FASTLY_ASSETS/$appId/$rel"
            coverCandidates += "$AKAMAI_ASSETS/$appId/$rel"
        }
        extractAssetPath(assetsFull["library_capsule"], preferredLanguage)?.let { rel ->
            coverCandidates += "$FASTLY_ASSETS/$appId/$rel"
        }
        coverCandidates += "$FASTLY_ASSETS/$appId/header.jpg"
        coverCandidates += "$AKAMAI_ASSETS/$appId/header.jpg"
        coverCandidates += "$FASTLY_ASSETS/$appId/library_600x900_2x.jpg"
        coverCandidates += "$FASTLY_ASSETS/$appId/library_600x900.jpg"

        extractAssetPath(assetsFull["library_hero"], preferredLanguage)?.let { rel ->
            heroCandidates += "$FASTLY_ASSETS/$appId/$rel"
            heroCandidates += "$AKAMAI_ASSETS/$appId/$rel"
        }
        heroCandidates += "$FASTLY_ASSETS/$appId/library_hero.jpg"
        heroCandidates += "$AKAMAI_ASSETS/$appId/library_hero.jpg"
        heroCandidates += "$FASTLY_ASSETS/$appId/header.jpg"

        val iconHash = common["icon"].asString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackIconHash?.trim()?.takeIf { it.isNotEmpty() }
        if (iconHash != null) {
            iconCandidates += "$COMMUNITY_ICONS/$appId/$iconHash.jpg"
        }
        iconCandidates += "$FASTLY_ASSETS/$appId/header.jpg"

        return SteamArtworkUrls(
            coverCandidates = coverCandidates.toList(),
            heroCandidates = heroCandidates.toList(),
            iconCandidates = iconCandidates.toList(),
        )
    }

    private fun extractAssetPath(assetNode: KeyValue, preferredLanguage: String): String? {
        if (assetNode === KeyValue.INVALID) return null
        for (tier in listOf("image2x", "image")) {
            val tierNode = assetNode[tier]
            if (tierNode === KeyValue.INVALID) continue
            tierNode[preferredLanguage].asString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            tierNode["english"].asString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            tierNode.children.firstOrNull()?.asString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    private fun extractAssociation(common: KeyValue, role: String): String? {
        val assoc = common["associations"]
        if (assoc === KeyValue.INVALID) return null
        for (c in assoc.children) {
            if (c["type"].asString()?.equals(role, ignoreCase = true) == true) {
                return c["name"].asString()?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun parseDlcList(raw: String?): Set<Int> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    private fun detectUnsupportedAntiCheat(common: KeyValue, extended: KeyValue): String? {
        val eulas = common["eulas"]
        if (eulas !== KeyValue.INVALID) {
            for (c in eulas.children) {
                val text = listOfNotNull(c["name"].asString(), c["url"].asString()).joinToString(" ")
                    .lowercase(Locale.ROOT)
                when {
                    "easy anti-cheat" in text || "easyanticheat" in text -> return "Easy Anti-Cheat"
                    "battleye" in text -> return "BattlEye"
                    "vanguard" in text -> return "Vanguard"
                    "ricochet" in text -> return "RICOCHET"
                }
            }
        }
        val deckCompat = common["steam_deck_compatibility"]
        if (deckCompat !== KeyValue.INVALID && deckCompat["category"].asInteger(0) == 1) {
            val tests = deckCompat["tests"]
            if (tests !== KeyValue.INVALID) {
                for (t in tests.children) {
                    val token = t["token"].asString()?.lowercase(Locale.ROOT).orEmpty()
                    if ("anticheat" in token && "unsupported" in token) {
                        return "Anti-Cheat"
                    }
                }
            }
        }
        val antiCheatExt = extended["anticheat"].asString()?.trim()
        if (!antiCheatExt.isNullOrEmpty()) return antiCheatExt
        return null
    }

    fun sanitizeRelPath(raw: String): String? {
        val normalized = raw.replace('\\', '/').trim().trimStart('/')
        if (normalized.isEmpty() || '\u0000' in normalized) return null
        if (normalized.length >= 2 && normalized[1] == ':') return null
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        if (segments.any { it == "." || it == ".." }) return null
        return segments.joinToString("/")
    }

    internal fun splitArgs(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        val cur = StringBuilder()
        var inQuote = false
        var quoteChar = '"'
        for (ch in trimmed) {
            when {
                inQuote && ch == quoteChar -> inQuote = false
                !inQuote && (ch == '"' || ch == '\'') -> {
                    inQuote = true
                    quoteChar = ch
                }
                !inQuote && ch.isWhitespace() -> {
                    if (cur.isNotEmpty()) {
                        result += cur.toString()
                        cur.setLength(0)
                    }
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) result += cur.toString()
        return result
    }
}

/** Fallback `.exe` selector when AppInfo `config.launch` has no matching file. */
object ExePicker {
    private val IGNORED_PATTERNS = listOf(
        "unins",
        "uninstall",
        "crashhandler",
        "crashreport",
        "unitycrashhandler",
        "ue4prereq",
        "vc_redist",
        "vcredist",
        "dxsetup",
        "dotnet",
        "redist",
        "setup",
        "helper",
        "updater",
    )

    fun pick(files: Collection<String>, gameTitle: String): String? {
        val exes = files.filter { it.endsWith(".exe", ignoreCase = true) }
        if (exes.isEmpty()) return null
        val titleTokens = gameTitle.lowercase(Locale.ROOT)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 }
            .toSet()

        return exes.minWithOrNull(
            compareBy<String>(
                { path ->
                    val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
                    if (IGNORED_PATTERNS.any { it in name }) 1 else 0
                },
                { path -> path.count { it == '/' } },
                { path ->
                    val stem = path.substringAfterLast('/').substringBeforeLast('.').lowercase(Locale.ROOT)
                    if (titleTokens.any { it in stem }) 0 else 1
                },
                { it.length },
                { it.lowercase(Locale.ROOT) },
            ),
        )
    }
}
