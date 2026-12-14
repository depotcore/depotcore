package io.github.depotcore.core

import java.util.Locale

/**
 * Pure Kotlin path sanitization, installed build-token parsing, and launch-target resolution.
 *
 * Decoupled from Steam PICS / VDF parsing so anonymous or alternate depot sources can reuse
 * launch resolution without pulling in `javasteam`.
 */
object SteamLaunchResolver {
    /** Parses build token (`"b:<build>;<depot>:<manifest>,..."`) into a `depotId -> manifestGid` map. */
    fun parseInstalledManifests(installedToken: String?): Map<Int, Long> {
        if (installedToken.isNullOrBlank()) return emptyMap()
        val semicolon = installedToken.indexOf(';')
        if (semicolon < 0 || semicolon + 1 >= installedToken.length) return emptyMap()
        val result = LinkedHashMap<Int, Long>()
        for (entry in installedToken.substring(semicolon + 1).split(',')) {
            val parts = entry.split(':')
            if (parts.size != 2) continue
            val depotId = parts[0].toIntOrNull() ?: continue
            val manifest = parts[1].toULongOrNull()?.toLong() ?: parts[1].toLongOrNull() ?: continue
            result[depotId] = manifest
        }
        return result
    }

    /** Maps a BCP-47 locale (e.g. `"zh-CN"`, `"zh_TW"`, `"es-419"`, `"en-US"`) to Steam's depot language key. */
    fun steamLanguageForLocale(localeTag: String?): String {
        val lower = localeTag?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT).orEmpty()
        return when {
            lower.startsWith("zh-tw") || lower.startsWith("zh-hk") ||
                lower.startsWith("zh-mo") || lower.startsWith("zh-hant") -> "tchinese"
            lower.startsWith("zh") -> "schinese"
            lower.startsWith("ja") -> "japanese"
            lower.startsWith("ko") -> "koreana"
            lower.startsWith("fr") -> "french"
            lower.startsWith("de") -> "german"
            lower.startsWith("es-419") || lower.startsWith("es-mx") ||
                lower.startsWith("es-ar") || lower.startsWith("es-co") ||
                lower.startsWith("es-cl") || lower.startsWith("es-pe") -> "latam"
            lower.startsWith("es") -> "spanish"
            lower.startsWith("ru") -> "russian"
            lower.startsWith("pt-br") -> "brazilian"
            lower.startsWith("pt") -> "portuguese"
            lower.startsWith("it") -> "italian"
            lower.startsWith("pl") -> "polish"
            lower.startsWith("uk") -> "ukrainian"
            lower.startsWith("tr") -> "turkish"
            lower.startsWith("th") -> "thai"
            lower.startsWith("vi") -> "vietnamese"
            lower.startsWith("nl") -> "dutch"
            lower.startsWith("sv") -> "swedish"
            lower.startsWith("cs") -> "czech"
            lower.startsWith("hu") -> "hungarian"
            lower.startsWith("da") -> "danish"
            lower.startsWith("fi") -> "finnish"
            lower.startsWith("no") || lower.startsWith("nb") || lower.startsWith("nn") -> "norwegian"
            lower.startsWith("ro") -> "romanian"
            lower.startsWith("el") -> "greek"
            lower.startsWith("bg") -> "bulgarian"
            lower.startsWith("id") || lower.startsWith("in") -> "indonesian"
            else -> "english"
        }
    }

    /**
     * Infers whether a Windows launch target is 32-bit ([SteamBinaryArch.X86]) or 64-bit
     * ([SteamBinaryArch.X64]) using available Steam metadata and manifest file lists:
     * 1. Explicit `osArch` on the matching [SteamLaunchEntry] (`"32"` / `"64"`).
     * 2. `steam_api.dll` vs `steam_api64.dll` in the same directory as [exeRelPath].
     * 3. `steam_api.dll` vs `steam_api64.dll` anywhere in [installedFiles] when unambiguous.
     * 4. Unambiguous `osArch` across [depots].
     *
     * Returns `null` when evidence is absent or ambiguous (callers typically default to [SteamBinaryArch.X64]).
     */
    fun inferBinaryArch(
        exeRelPath: String? = null,
        launchEntries: List<SteamLaunchEntry> = emptyList(),
        installedFiles: Collection<String> = emptyList(),
        depots: List<SteamDepotSpec> = emptyList(),
    ): SteamBinaryArch? {
        val normExe = exeRelPath?.replace('\\', '/')?.trimStart('/')?.lowercase(Locale.ROOT).orEmpty()
        if (normExe.isNotEmpty() && launchEntries.isNotEmpty()) {
            val matchedEntry = launchEntries.firstOrNull {
                it.exeRelPath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT) == normExe
            }
            SteamBinaryArch.fromWireName(matchedEntry?.osArch)?.let { return it }
        }

        if (installedFiles.isNotEmpty()) {
            val normalizedFiles = installedFiles.map { it.replace('\\', '/').trimStart('/') }
            if (normExe.isNotEmpty()) {
                val exeDir = normExe.substringBeforeLast('/', missingDelimiterValue = "")
                var sameDir32 = false
                var sameDir64 = false
                for (path in normalizedFiles) {
                    val lower = path.lowercase(Locale.ROOT)
                    val dir = lower.substringBeforeLast('/', missingDelimiterValue = "")
                    if (dir != exeDir) continue
                    val name = lower.substringAfterLast('/')
                    if (name == "steam_api.dll") sameDir32 = true
                    if (name == "steam_api64.dll") sameDir64 = true
                }
                if (sameDir32 && !sameDir64) return SteamBinaryArch.X86
                if (sameDir64 && !sameDir32) return SteamBinaryArch.X64
            }

            var any32 = false
            var any64 = false
            for (path in normalizedFiles) {
                val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
                if (name == "steam_api.dll") any32 = true
                if (name == "steam_api64.dll") any64 = true
            }
            if (any32 && !any64) return SteamBinaryArch.X86
            if (any64 && !any32) return SteamBinaryArch.X64
        }

        val depotArches = depots.mapNotNullTo(LinkedHashSet()) { SteamBinaryArch.fromWireName(it.osArch) }
        if (depotArches.size == 1) return depotArches.first()

        return null
    }

    /**
     * Reads the Windows PE COFF header `Machine` field from an installed `.exe` to determine
     * whether it is 32-bit x86 (`0x014C`) or 64-bit (`0x8664` / `0xAA64` / `0xA641`).
     * Returns `null` when the bytes cannot be read or are not a valid PE image.
     */
    fun detectPeBinaryArch(readAt: (offset: Long, length: Int) -> ByteArray?): SteamBinaryArch? {
        val dos = readAt(0L, 64) ?: return null
        if (dos.size < 64 || dos[0].toInt() != 0x4D || dos[1].toInt() != 0x5A) return null
        val peOffset =
            (dos[60].toInt() and 0xFF) or
                ((dos[61].toInt() and 0xFF) shl 8) or
                ((dos[62].toInt() and 0xFF) shl 16) or
                ((dos[63].toInt() and 0xFF) shl 24)
        if (peOffset < 0 || peOffset > 16 * 1024 * 1024) return null
        val pe = readAt(peOffset.toLong(), 6) ?: return null
        if (pe.size < 6) return null
        if (pe[0].toInt() != 0x50 || pe[1].toInt() != 0x45 || pe[2].toInt() != 0 || pe[3].toInt() != 0) {
            return null
        }
        val machine = (pe[4].toInt() and 0xFF) or ((pe[5].toInt() and 0xFF) shl 8)
        return when (machine) {
            0x014C -> SteamBinaryArch.X86
            0x8664, 0xAA64, 0xA641 -> SteamBinaryArch.X64
            else -> null
        }
    }

    /** Builds validated [SteamLaunchTarget] list matching existing files inside the installed directory. */
    fun resolveLaunchTargets(
        launchEntries: List<SteamLaunchEntry>,
        gameTitle: String,
        installedFiles: Collection<String>,
        installedDirs: Set<String>,
        depots: List<SteamDepotSpec> = emptyList(),
        peArchReader: ((String) -> SteamBinaryArch?)? = null,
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
        val seenTarget = HashSet<Triple<String, String, List<String>>>()
        for (entry in launchEntries) {
            val actualExe = fileByLower[entry.exeRelPath.lowercase(Locale.ROOT)] ?: continue
            if (!actualExe.endsWith(".exe", ignoreCase = true)) continue

            val resolvedDir = entry.workingDirRel
                ?.takeIf { it.isNotBlank() }
                ?.let { dirByLower[it.lowercase(Locale.ROOT)] }

            val key = Triple(
                actualExe.lowercase(Locale.ROOT),
                resolvedDir?.lowercase(Locale.ROOT).orEmpty(),
                entry.args,
            )
            if (!seenTarget.add(key)) continue

            matched += SteamLaunchTarget(
                exeRelPath = actualExe,
                workingDirRel = resolvedDir,
                args = entry.args,
                label = entry.description?.takeIf { it.isNotBlank() } ?: gameTitle,
                primary = matched.isEmpty(),
                binaryArch = peArchReader?.invoke(actualExe) ?: inferBinaryArch(
                    exeRelPath = actualExe,
                    launchEntries = launchEntries,
                    installedFiles = installedFiles,
                    depots = depots,
                ),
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
                binaryArch = peArchReader?.invoke(picked) ?: inferBinaryArch(
                    exeRelPath = picked,
                    launchEntries = launchEntries,
                    installedFiles = installedFiles,
                    depots = depots,
                ),
            ),
        )
    }

    /** Normalizes Windows/POSIX relative depot paths and rejects traversal or drive-letter escapes. */
    fun sanitizeRelPath(raw: String): String? {
        val normalized = raw.replace('\\', '/').trim().trimStart('/')
        if (normalized.isEmpty() || '\u0000' in normalized) return null
        if (normalized.length >= 2 && normalized[1] == ':') return null
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        if (segments.any { it == "." || it == ".." }) return null
        return segments.joinToString("/")
    }

    /** Splits a launch argument string while preserving single- and double-quoted tokens. */
    fun splitArgs(raw: String): List<String> {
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

/** Fallback `.exe` selector when launch metadata has no matching installed file. */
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
