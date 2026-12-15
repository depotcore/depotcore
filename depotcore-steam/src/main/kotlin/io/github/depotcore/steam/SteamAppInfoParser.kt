package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.KeyValue
import io.github.depotcore.core.DepotSelector
import io.github.depotcore.core.SteamArtworkUrls
import io.github.depotcore.core.SteamBranchSpec
import io.github.depotcore.core.SteamCloudQuota
import io.github.depotcore.core.SteamCloudRootOverride
import io.github.depotcore.core.SteamCompatTier
import io.github.depotcore.core.SteamControllerSupport
import io.github.depotcore.core.SteamDepotSpec
import io.github.depotcore.core.SteamFrameCompat
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.core.SteamLaunchEntry
import io.github.depotcore.core.SteamLaunchResolver
import io.github.depotcore.core.SteamSaveFileRule
import java.util.Locale

/**
 * Pure Kotlin parser for Steam PICS AppInfo VDF (`KeyValue`) trees.
 *
 * Implements community best practices from SteamKit2 / DepotDownloader / Pluvia:
 * - Filters `common.type` to playable `"game"` / `"demo"` entries.
 * - Filters mutually exclusive `osarch` depots (`"64"` preferred over `"32"`, falling back to `"32"`
 *   when a title only ships 32-bit depots) so 32-bit and 64-bit binaries never overwrite each other.
 * - Handles `depotfromapp` references, skips `sharedinstall` redistributables, and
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
        val (compatTier, compatNote) = parseFrameCompatibility(common["steam_frame_compatibility"])
        val antiCheat = detectUnsupportedAntiCheat(common, extended)
        val controllerSupport = SteamFrameCompat.parseControllerSupport(common["controller_support"].asString())
        val preferDirectTouch = SteamFrameCompat.preferDirectTouch(
            absoluteMouseCoordinates = extended["absolutemousecoordinates"].asBoolean(false),
            controllerSupport = controllerSupport,
        )

        val depotsNode = root["depots"]
        val referencedApps = collectDepotFromApps(depotsNode)
        val sharedRedistDepots = collectSharedRedistDepots(depotsNode)
        val ufsNode = root["ufs"]
        val cloudSavePaths = parseSaveFiles(ufsNode["savefiles"])
        val cloudQuota = parseCloudQuota(ufsNode)
        val cloudRootOverrides = parseRootOverrides(ufsNode["rootoverrides"])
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
        val ownedDlcIds = LinkedHashSet<Int>()
        for (dlcId in dlcSet) {
            if (dlcId in ownedAppIds) ownedDlcIds += dlcId
        }
        for (br in branches) {
            for (depot in br.depots) {
                val dlcId = depot.dlcAppId
                if (dlcId != null && (dlcId in ownedAppIds || depot.depotId in ownedDepotIds)) {
                    ownedDlcIds += dlcId
                }
            }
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
            ownedDlcIds = ownedDlcIds,
            sharedRedistDepotIds = sharedRedistDepots,
            cloudSavePaths = cloudSavePaths,
            cloudQuota = cloudQuota,
            cloudRootOverrides = cloudRootOverrides,
            compatTier = compatTier,
            compatNote = compatNote,
            controllerSupport = controllerSupport,
            preferDirectTouch = preferDirectTouch,
        )
    }

    /** Extracts Steamworks Common Redistributables (`228980` / `sharedinstall`) depot IDs. */
    fun collectSharedRedistDepots(depotsNode: KeyValue): Set<Int> {
        if (depotsNode === KeyValue.INVALID) return emptySet()
        val ids = LinkedHashSet<Int>()
        for (child in depotsNode.children) {
            val key = child.name ?: continue
            if (key in NON_DEPOT_KEYS) continue
            val depotId = key.toIntOrNull() ?: continue
            val fromApp = child["depotfromapp"].asInteger(0)
            if (child["sharedinstall"].asBoolean(false) || fromApp == COMMON_REDIST_APP_ID) {
                ids += depotId
            }
        }
        return ids
    }

    /** Extracts Windows save locations from Steam AppInfo `ufs.savefiles`. */
    fun parseSaveFiles(saveFilesNode: KeyValue): List<SteamSaveFileRule> {
        if (saveFilesNode === KeyValue.INVALID) return emptyList()
        val out = ArrayList<SteamSaveFileRule>()
        for (child in saveFilesNode.children) {
            val platforms = child["platforms"]
            if (platforms !== KeyValue.INVALID && platforms.children.isNotEmpty()) {
                val hasWindows = platforms.children.any {
                    val v = it.asString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    v == "windows" || v == "all"
                }
                if (!hasWindows) continue
            }
            val rootName = child["root"].asString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val path = child["path"].asString()?.trim().orEmpty()
            val pattern = child["pattern"].asString()?.trim()?.takeIf { it.isNotEmpty() }
            val recursive = child["recursive"].asBoolean(false)
            val siblings = parseSiblingExtensions(child["siblings"])
            out += SteamSaveFileRule(
                root = rootName,
                path = path,
                pattern = pattern,
                recursive = recursive,
                siblings = siblings,
            )
        }
        return out
    }

    internal fun parseSiblingExtensions(node: KeyValue): List<String> {
        if (node === KeyValue.INVALID) return emptyList()
        val rawValues =
            if (node.children.isNotEmpty()) {
                node.children.mapNotNull { it.asString() }
            } else {
                listOfNotNull(node.asString())
            }
        val out = LinkedHashSet<String>()
        for (raw in rawValues) {
            for (token in raw.split(';', ',')) {
                val cleaned = token.trim().trimStart('*', '.').lowercase(Locale.ROOT)
                if (cleaned.isEmpty()) continue
                if ('/' in cleaned || '\\' in cleaned || '*' in cleaned || '?' in cleaned) continue
                out += cleaned
            }
        }
        return out.toList()
    }

    /** Extracts Steam Cloud storage quota (`ufs.quota` / `ufs.maxnumfiles`). */
    fun parseCloudQuota(ufsNode: KeyValue): SteamCloudQuota {
        if (ufsNode === KeyValue.INVALID) return SteamCloudQuota()
        val maxBytes = ufsNode["quota"].asLong(0L).coerceAtLeast(0L)
        val maxFiles = ufsNode["maxnumfiles"].asInteger(0).coerceAtLeast(0)
        return SteamCloudQuota(maxBytes = maxBytes, maxNumFiles = maxFiles)
    }

    /** Extracts OS root remapping rules from Steam AppInfo `ufs.rootoverrides`. */
    fun parseRootOverrides(overridesNode: KeyValue): List<SteamCloudRootOverride> {
        if (overridesNode === KeyValue.INVALID) return emptyList()
        val out = ArrayList<SteamCloudRootOverride>()
        for (child in overridesNode.children) {
            val rootName = child["root"].asString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val osName = child["os"].asString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val useInstead = child["useinstead"].asString()?.trim()?.takeIf { it.isNotEmpty() } ?: rootName
            val addPath = child["addpath"].asString()?.trim()?.takeIf { it.isNotEmpty() }
            val replacements = ArrayList<Pair<String, String>>()
            val transforms = child["pathtransforms"]
            if (transforms !== KeyValue.INVALID) {
                for (t in transforms.children) {
                    val find = t["find"].asString().orEmpty()
                    val replace = t["replace"].asString().orEmpty()
                    if (find.isNotEmpty()) replacements += find to replace
                }
            }
            out += SteamCloudRootOverride(
                root = rootName,
                os = osName,
                useInstead = useInstead,
                addPath = addPath,
                pathReplacements = replacements,
            )
        }
        return out
    }

    private const val COMMON_REDIST_APP_ID = 228980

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
    ): List<SteamDepotSpec> {
        val depots = ArrayList<SteamDepotSpec>()
        val seenDepotIds = HashSet<Int>()

        for (child in depotsNode.children) {
            val key = child.name ?: continue
            if (key in NON_DEPOT_KEYS) continue
            val depotId = key.toIntOrNull() ?: continue
            if (!seenDepotIds.add(depotId)) continue

            // Skip Steam shared redistributables (VC++/DirectX/etc., e.g. app 228980).
            // `systemdefined` alone is not a skip signal: Valve Source titles (Portal 2, TF2, ...)
            // mark their actual base-game depots `systemdefined`; only the `sharedinstall` /
            // `depotfromapp` pair identifies redistributable payloads.
            if (child["sharedinstall"].asBoolean(false)) continue

            val config = child["config"]
            if (config["lowviolence"].asBoolean(false)) continue

            val osList = config["oslist"].asString()?.lowercase(Locale.ROOT).orEmpty()
            if (osList.isNotEmpty() && !osList.contains("windows")) continue

            val lang = config["language"].asString()?.trim()?.lowercase(Locale.ROOT).orEmpty()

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
            if (manifestNode === KeyValue.INVALID && fromApp > 0 && fromApp != appId) {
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

        return DepotSelector.filter(
            depots = depots,
            preferredLanguage = preferredLanguage,
            preferredArch = preferredArch,
        )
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
            val cleanExe = SteamLaunchResolver.sanitizeRelPath(rawExe) ?: continue
            if (!cleanExe.endsWith(".exe", ignoreCase = true)) continue

            val cfg = child["config"]
            val osList = cfg["oslist"].asString()?.lowercase(Locale.ROOT).orEmpty()
            if (osList.isNotEmpty() && !osList.contains("windows")) continue

            val ownsDlc = cfg["ownsdlc"].asInteger(0)
            if (ownsDlc > 0 && ownedAppIds.isNotEmpty() && ownsDlc !in ownedAppIds) continue

            val type = child["type"].asString()?.trim()?.lowercase(Locale.ROOT)
            val osArch = cfg["osarch"].asString()?.trim()
            val workingDir = child["workingdir"].asString()?.trim()?.takeIf { it.isNotEmpty() }
                ?.let(SteamLaunchResolver::sanitizeRelPath)
            val args = SteamLaunchResolver.splitArgs(child["arguments"].asString().orEmpty())
            val desc = child["description"].asString()?.trim()?.takeIf { it.isNotEmpty() }

            val priority = launchRank(type, osArch)
            entries += priority to SteamLaunchEntry(
                exeRelPath = cleanExe,
                workingDirRel = workingDir,
                args = args,
                description = desc,
                type = type,
                osArch = osArch,
                launchOptionKey = child.name?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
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
        val logoCandidates = LinkedHashSet<String>()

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

        extractAssetPath(assetsFull["library_logo"], preferredLanguage)?.let { rel ->
            logoCandidates += "$FASTLY_ASSETS/$appId/$rel"
            logoCandidates += "$AKAMAI_ASSETS/$appId/$rel"
        }
        logoCandidates += "$FASTLY_ASSETS/$appId/logo.png"
        logoCandidates += "$AKAMAI_ASSETS/$appId/logo.png"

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
            logoCandidates = logoCandidates.toList(),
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
        for (compatKey in listOf("steam_frame_compatibility", "steam_deck_compatibility")) {
            val compat = common[compatKey]
            if (compat !== KeyValue.INVALID) {
                val category = compat["category"].asInteger(0)
                val tests = compat["tests"]
                if (tests !== KeyValue.INVALID) {
                    val tokens = tests.children.mapNotNull { it["token"].asString() }
                    SteamFrameCompat.detectAntiCheatFromTokens(category, tokens)?.let { return it }
                }
            }
        }
        val antiCheatExt = extended["anticheat"].asString()?.trim()
        if (!antiCheatExt.isNullOrEmpty()) return antiCheatExt
        return null
    }

    private fun parseFrameCompatibility(frameNode: KeyValue): Pair<SteamCompatTier, String?> {
        if (frameNode === KeyValue.INVALID) return SteamCompatTier.UNKNOWN to null
        val tier = SteamFrameCompat.parseCategory(frameNode["category"].asInteger(0))
        val testsNode = frameNode["tests"]
        val tests = if (testsNode !== KeyValue.INVALID) {
            testsNode.children.mapNotNull { child ->
                val token = child["token"].asString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                child["display"].asInteger(0) to token
            }
        } else {
            emptyList()
        }
        return tier to SteamFrameCompat.summarizeTestTokens(tests)
    }
}
