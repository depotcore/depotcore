package io.github.depotcore.core

import java.util.Locale

/** One resolved local directory + glob rule to scan via the host's multi-root `FileBroker`. */
data class ResolvedCloudScanRule(
    /** Canonical Valve cloud prefix (e.g. `%WinAppDataLocalLow%`, or `""` for `ISteamRemoteStorage`). */
    val cloudPrefix: String,
    /** Broker virtual root directory (e.g. `appdata_locallow` or `appdata_roaming/GSE Saves/588430/remote`). */
    val brokerBaseDir: String,
    /** Relative sub-path inside [brokerBaseDir] (normalized `/`-separated, may be empty). */
    val subPath: String,
    /** Filename glob pattern (e.g. `*.sav`, `*`). */
    val pattern: String,
    val recursive: Boolean,
    /** Companion file extensions (lowercased, without leading dot, e.g. `["tga", "txt"]`). */
    val siblings: List<String> = emptyList(),
    /** True when this rule maps `ISteamRemoteStorage` (`root = 0`, no `%...%` prefix). */
    val isRemoteStorage: Boolean = false,
) {
    /** Full broker directory path to start scanning from. */
    val brokerScanDir: String
        get() = if (subPath.isEmpty()) brokerBaseDir else "$brokerBaseDir/$subPath"
}

/**
 * Pure path mapper between Valve Steam Cloud canonical filenames and Amphora's 8 generic virtual
 * `CloudSaveRoots` (`documents`, `appdata_local`, `appdata_locallow`, `appdata_roaming`,
 * `saved_games`, `public_documents`, `game`, `runtime`).
 *
 * Handles both Auto-Cloud (`%WinMyDocuments%...` / `%WinAppDataLocalLow%...`) and
 * `ISteamRemoteStorage` (`root = 0`, no `%...%` prefix) across all launch modes.
 */
class SteamCloudPathMapper(
    private val steamId64: Long,
    private val saveRules: List<SteamSaveFileRule>,
    private val rootOverrides: List<SteamCloudRootOverride> = emptyList(),
    /**
     * Broker directory prefix for `ISteamRemoteStorage` (`root = 0`), e.g.:
     * - `runtime/valve-steam/userdata/<steam3Id>/<appId>/remote` (`ONLINE_DOCKHOST`)
     * - `appdata_roaming/GSE Saves/<appId>/remote` (`OFFLINE_COLDCLIENT`)
     * - `null` (`DIRECT` mode: unmapped)
     */
    private val remoteStorageBrokerDir: String? = null,
) {
    private val steam3AccountId: Long = steam3AccountId(steamId64)

    /** Normalizes [cloudPath] into a canonical comparison key using this mapper's [steamId64]. */
    fun normalizeKey(cloudPath: String): String = normalizeKey(cloudPath, steamId64)

    /** All local scan rules (Auto-Cloud `ufs.savefiles` + `ISteamRemoteStorage` when active). */
    val scanRules: List<ResolvedCloudScanRule> by lazy { buildScanRules() }

    /**
     * Maps a Valve canonical cloud path (as returned by `GetAppFileChangelist`) to a safe
     * `/`-separated virtual path for `CloudSaveFileBroker`, or null if unsupported/unsafe.
     */
    fun cloudPathToBrokerPath(cloudPath: String): String? {
        val raw = cloudPath.replace('\\', '/').trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith('%')) {
            val end = raw.indexOf('%', startIndex = 1)
            if (end <= 1) return null
            val rootToken = raw.substring(1, end)
            val rest = raw.substring(end + 1).trimStart('/')
            val brokerRoot = mapSteamRootToBrokerRoot(rootToken) ?: return null
            val safeRest = sanitizeRelativeSegments(expandPlaceholders(rest)) ?: return null
            if (safeRest.isEmpty()) return null
            return "$brokerRoot/$safeRest"
        }
        // No %...% prefix => Steam Cloud API / ISteamRemoteStorage (root = 0).
        val remoteBase = remoteStorageBrokerDir?.trim('/')?.takeIf { it.isNotEmpty() } ?: return null
        val safeRest = sanitizeRelativeSegments(raw) ?: return null
        if (safeRest.isEmpty()) return null
        return "$remoteBase/$safeRest"
    }

    /**
     * Converts a scanned local file at [brokerRelPath] (matched by [rule]) into the canonical
     * Valve Steam Cloud filename used by `ClientBeginFileUpload` / `ClientDeleteFile`.
     */
    fun brokerPathToCloudPath(brokerRelPath: String, rule: ResolvedCloudScanRule): String? {
        val normalized = brokerRelPath.replace('\\', '/').trim('/')
        val base = rule.brokerBaseDir.trim('/')
        if (normalized.equals(base, ignoreCase = true)) return null
        if (!normalized.regionMatches(0, base, 0, base.length, ignoreCase = true)) return null
        if (normalized.length <= base.length || normalized[base.length] != '/') return null
        val relUnderRoot = sanitizeRelativeSegments(normalized.substring(base.length + 1)) ?: return null
        if (relUnderRoot.isEmpty()) return null
        return if (rule.isRemoteStorage) {
            relUnderRoot
        } else {
            "${rule.cloudPrefix}$relUnderRoot"
        }
    }

    /** Returns true when [fileName] matches [pattern] (Windows-style case-insensitive glob). */
    fun matchesPattern(fileName: String, pattern: String): Boolean {
        val cleanPattern = pattern.trim().ifEmpty { "*" }
        if (cleanPattern == "*" || cleanPattern == "*.*") return true
        return globMatches(cleanPattern.lowercase(Locale.ROOT), fileName.lowercase(Locale.ROOT))
    }

    /**
     * Returns true when [fileName] matches a companion extension declared in [rule].siblings
     * paired with [rule].pattern's stem (e.g. `*.sav` + `tga` matches `*.tga`).
     */
    fun matchesSiblingPattern(fileName: String, rule: ResolvedCloudScanRule): Boolean {
        if (rule.siblings.isEmpty()) return false
        val cleanPattern = rule.pattern.trim().ifEmpty { "*" }
        val stemPattern = cleanPattern.substringBeforeLast('.', missingDelimiterValue = cleanPattern)
        val lowerName = fileName.lowercase(Locale.ROOT)
        return rule.siblings.any { ext -> globMatches("${stemPattern.lowercase(Locale.ROOT)}.$ext", lowerName) }
    }

    /**
     * Returns true when [candidateFileName] is a companion file for one of [primaryStemsLower]
     * in the same directory under [rule].siblings.
     */
    fun isSiblingOf(candidateFileName: String, primaryStemsLower: Set<String>, rule: ResolvedCloudScanRule): Boolean {
        if (rule.siblings.isEmpty() || primaryStemsLower.isEmpty()) return false
        val dot = candidateFileName.lastIndexOf('.')
        if (dot <= 0 || dot == candidateFileName.lastIndex) return false
        val stem = candidateFileName.substring(0, dot).lowercase(Locale.ROOT)
        val ext = candidateFileName.substring(dot + 1).lowercase(Locale.ROOT)
        return stem in primaryStemsLower && ext in rule.siblings
    }

    /** Returns true when [brokerRelPath] falls under any active local scan rule (safe for local delete). */
    fun matchesAnyScanRule(brokerRelPath: String): Boolean {
        val norm = brokerRelPath.replace('\\', '/').trim('/')
        for (rule in scanRules) {
            val scanDir = rule.brokerScanDir.trim('/')
            if (!norm.regionMatches(0, scanDir, 0, scanDir.length, ignoreCase = true)) continue
            if (norm.length <= scanDir.length || norm[scanDir.length] != '/') continue
            val remainder = norm.substring(scanDir.length + 1)
            if (!rule.recursive && '/' in remainder) continue
            val fileName = remainder.substringAfterLast('/')
            if (matchesPattern(fileName, rule.pattern) || matchesSiblingPattern(fileName, rule)) return true
        }
        return false
    }

    private fun buildScanRules(): List<ResolvedCloudScanRule> {
        val out = ArrayList<ResolvedCloudScanRule>()
        val windowsOverrides = rootOverrides.filter { it.os.equals("windows", ignoreCase = true) }
        for (rule in saveRules) {
            val override = windowsOverrides.firstOrNull { it.root.equals(rule.root, ignoreCase = true) }
            val effectiveRoot = override?.useInstead?.takeIf { it.isNotBlank() } ?: rule.root
            val brokerRoot = mapSteamRootToBrokerRoot(effectiveRoot) ?: continue
            var path = rule.path.replace('\\', '/')
            if (override != null) {
                for ((find, replace) in override.pathReplacements) {
                    if (find.isNotEmpty()) {
                        path = path.replace(find.replace('\\', '/'), replace.replace('\\', '/'), ignoreCase = true)
                    }
                }
                if (!override.addPath.isNullOrBlank()) {
                    val prefix = override.addPath.replace('\\', '/').trim('/')
                    val body = path.trim('/')
                    path = if (body.isEmpty()) prefix else "$prefix/$body"
                }
            }
            val expanded = expandPlaceholders(path)
            val safeSub = sanitizeRelativeSegments(expanded) ?: continue
            val canonicalToken = canonicalSteamRootToken(effectiveRoot) ?: effectiveRoot
            out += ResolvedCloudScanRule(
                cloudPrefix = "%$canonicalToken%",
                brokerBaseDir = brokerRoot,
                subPath = safeSub,
                pattern = rule.pattern?.trim()?.takeIf { it.isNotEmpty() } ?: "*",
                recursive = rule.recursive,
                siblings = normalizeSiblingExtensions(rule.siblings),
                isRemoteStorage = false,
            )
        }
        val remoteDir = remoteStorageBrokerDir?.trim('/')?.takeIf { it.isNotEmpty() }
        if (remoteDir != null) {
            out += ResolvedCloudScanRule(
                cloudPrefix = "",
                brokerBaseDir = remoteDir,
                subPath = "",
                pattern = "*",
                recursive = true,
                isRemoteStorage = true,
            )
        }
        return out
    }

    private fun expandPlaceholders(input: String): String = expandPlaceholders(input, steamId64)

    companion object {
        private const val INDIVIDUAL_STEAM_ID64_BASE = 76561197960265728L

        internal fun steam3AccountId(steamId64: Long): Long =
            if (steamId64 > INDIVIDUAL_STEAM_ID64_BASE) steamId64 - INDIVIDUAL_STEAM_ID64_BASE else 0L

        internal fun expandPlaceholders(input: String, steamId64: Long): String {
            var result = input
            if (steamId64 > 0L) {
                result = result.replace("{64BitSteamID}", steamId64.toString(), ignoreCase = true)
            }
            val steam3 = steam3AccountId(steamId64)
            if (steam3 > 0L) {
                result = result.replace("{Steam3AccountID}", steam3.toString(), ignoreCase = true)
            }
            return result
        }

        /** Returns lowercased filename stem (before the last dot, or the whole name if no dot). */
        fun fileStemLower(fileName: String): String {
            val dot = fileName.lastIndexOf('.')
            return (if (dot > 0) fileName.substring(0, dot) else fileName).lowercase(Locale.ROOT)
        }

        private fun normalizeSiblingExtensions(raw: List<String>): List<String> {
            if (raw.isEmpty()) return emptyList()
            val out = LinkedHashSet<String>()
            for (item in raw) {
                for (token in item.split(';', ',')) {
                    val cleaned = token.trim().trimStart('*', '.').lowercase(Locale.ROOT)
                    if (cleaned.isEmpty()) continue
                    if ('/' in cleaned || '\\' in cleaned || '*' in cleaned || '?' in cleaned) continue
                    out += cleaned
                }
            }
            return out.toList()
        }

        /** Joins Valve's `path_prefixes[idx]` + `file_name` into one canonical cloud path. */
        fun combineChangelistPath(prefix: String?, fileName: String): String {
            val cleanName = fileName.replace('\\', '/').trimStart('/')
            val cleanPrefix = prefix?.replace('\\', '/')?.trim().orEmpty()
            if (cleanPrefix.isEmpty()) return cleanName
            return if (cleanPrefix.endsWith('%') || cleanPrefix.endsWith('/')) {
                "$cleanPrefix$cleanName"
            } else {
                "$cleanPrefix/$cleanName"
            }
        }

        /**
         * Normalizes a cloud path for case-insensitive map keys, canonicalizing known root token
         * aliases (`%MyDocuments%` -> `%winmydocuments%`, `%WinAppDataLLocalLow%` ->
         * `%winappdatalocallow%`, etc.), expanding `{64BitSteamID}` / `{Steam3AccountID}` when
         * [steamId64] is supplied, and normalizing path separators/segments.
         */
        fun normalizeKey(cloudPath: String, steamId64: Long = 0L): String {
            val raw = cloudPath.replace('\\', '/').trim()
            if (raw.startsWith('%')) {
                val end = raw.indexOf('%', startIndex = 1)
                if (end > 1) {
                    val rootToken = raw.substring(1, end)
                    val canonicalRoot = canonicalSteamRootToken(rootToken) ?: rootToken
                    val expandedRest = expandPlaceholders(raw.substring(end + 1), steamId64)
                    val normalizedRest = sanitizeRelativeSegments(expandedRest) ?: expandedRest.trimStart('/')
                    return "%${canonicalRoot.lowercase(Locale.ROOT)}%${normalizedRest.lowercase(Locale.ROOT)}"
                }
            }
            val expanded = expandPlaceholders(raw, steamId64)
            val normalized = sanitizeRelativeSegments(expanded) ?: expanded.trim('/')
            return normalized.lowercase(Locale.ROOT)
        }

        internal fun mapSteamRootToBrokerRoot(steamRoot: String): String? = when (steamRoot.lowercase(Locale.ROOT)) {
            "winmydocuments", "mydocuments" -> "documents"
            "winappdatalocal", "appdatalocal" -> "appdata_local"
            "winappdatallocallow", "winappdatalocallow", "appdatalocallow" -> "appdata_locallow"
            "winappdataroaming", "appdataroaming" -> "appdata_roaming"
            "winsavedgames", "savedgames" -> "saved_games"
            "winpublicdocuments", "publicdocuments" -> "public_documents"
            "gameinstall" -> "game"
            else -> null
        }

        private fun canonicalSteamRootToken(steamRoot: String): String? = when (steamRoot.lowercase(Locale.ROOT)) {
            "winmydocuments", "mydocuments" -> "WinMyDocuments"
            "winappdatalocal", "appdatalocal" -> "WinAppDataLocal"
            "winappdatallocallow", "winappdatalocallow", "appdatalocallow" -> "WinAppDataLocalLow"
            "winappdataroaming", "appdataroaming" -> "WinAppDataRoaming"
            "winsavedgames", "savedgames" -> "WinSavedGames"
            "winpublicdocuments", "publicdocuments" -> "WinPublicDocuments"
            "gameinstall" -> "gameinstall"
            else -> null
        }

        internal fun sanitizeRelativeSegments(rawPath: String): String? {
            val trimmed = rawPath.replace('\\', '/').trim('/')
            if (trimmed.isEmpty()) return ""
            if ('\u0000' in trimmed) return null
            val parts = trimmed.split('/')
            val out = ArrayList<String>(parts.size)
            for (part in parts) {
                if (part.isEmpty() || part == ".") continue
                if (part == ".." || ':' in part) return null
                out += part
            }
            return out.joinToString("/")
        }

        internal fun globMatches(pattern: String, text: String): Boolean {
            var pi = 0
            var ti = 0
            var starIdx = -1
            var matchIdx = 0
            while (ti < text.length) {
                when {
                    pi < pattern.length && (pattern[pi] == '?' || pattern[pi] == text[ti]) -> {
                        pi++
                        ti++
                    }
                    pi < pattern.length && pattern[pi] == '*' -> {
                        starIdx = pi
                        matchIdx = ti
                        pi++
                    }
                    starIdx != -1 -> {
                        pi = starIdx + 1
                        matchIdx++
                        ti = matchIdx
                    }
                    else -> return false
                }
            }
            while (pi < pattern.length && pattern[pi] == '*') pi++
            return pi == pattern.length
        }
    }
}
