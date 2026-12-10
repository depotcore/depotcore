package io.github.depotcore.steam

import `in`.dragonbra.javasteam.types.KeyValue
import java.util.Locale

/** Per-game Steam Play / Proton compatibility hints parsed from Valve AppID `891390`. */
data class SteamPlayCompatRule(
    val appId: Int,
    val flags: Set<String> = emptySet(),
    val env: Map<String, String> = emptyMap(),
    val args: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = env.isEmpty() && args.isEmpty()
}

/**
 * Pure Kotlin parser for Valve's `SteamPlay 2.0 Manifests` PICS AppInfo (`appId = 891390`).
 *
 * Verified against real Valve PICS `891390.vdf` structure:
 * - `extended.compat_tools`: Proton / Steam Linux Runtime tool catalog.
 * - `extended.app_mappings.<appid>`: per-game default `tool` selection (`config` is usually `"none"`).
 * - `extended.app_compat_configs.<appid>`: per-game compatibility overrides with:
 *   - `config`: comma-separated Proton flags (`oldglstr`, `noesync,nofsync`, `noforcelgadd`,
 *     `heapdelayfree`, `nowritewatch`, `vkd3dfl12`, `nod3d10`, `cmdlineappend:-changedir`, etc.)
 *   - `environment`: colon-separated `KEY=VALUE:KEY2=VALUE2` pairs (strictly allowlisted to
 *     portable Wine/DXVK/VKD3D/Proton variables; SteamOS/RADV/Gamescope/LD_* desktop-only vars
 *     are dropped).
 */
object SteamPlayCompatParser {
    const val STEAMPLAY_MANIFEST_APP_ID: Int = 891390

    private val FLAG_ENV_MAP: Map<String, Map<String, String>> = mapOf(
        "wined3d" to mapOf("PROTON_USE_WINED3D" to "1"),
        "wined3d11" to mapOf("PROTON_USE_WINED3D" to "1"),
        "nofsync" to mapOf("PROTON_NO_FSYNC" to "1", "WINEFSYNC" to "0"),
        "noesync" to mapOf("PROTON_NO_FSYNC" to "1", "WINEFSYNC" to "0"),
        "heapdelayfree" to mapOf("WINE_HEAP_DELAY_FREE" to "1"),
        "heapzeromemory" to mapOf("WINE_HEAP_ZERO_MEMORY" to "1"),
        "heaptopdown" to mapOf("WINE_HEAP_TOP_DOWN" to "1"),
        "oldglstr" to mapOf("MESA_EXTENSION_MAX_YEAR" to "2003"),
        "nod3d11" to mapOf("PROTON_NO_D3D11" to "1"),
        "nod3d10" to mapOf("PROTON_NO_D3D10" to "1"),
        "noforcelgadd" to mapOf("WINE_LARGE_ADDRESS_AWARE" to "0"),
        "forcelgadd" to mapOf("WINE_LARGE_ADDRESS_AWARE" to "1"),
        "nowritewatch" to mapOf("PROTON_NO_WRITE_WATCH" to "1", "WINE_DISABLE_WRITE_WATCH" to "1"),
        "vkd3dfl12" to mapOf("VKD3D_FEATURE_LEVEL" to "12_0"),
        "nomfdxgiman" to mapOf("WINE_DO_NOT_CREATE_DXGI_DEVICE_MANAGER" to "1"),
        "nohardwarescheduling" to mapOf("WINE_DISABLE_HARDWARE_SCHEDULING" to "1"),
        "fnad3d11" to mapOf("FNA3D_FORCE_DRIVER" to "D3D11"),
    )

    private val ALLOWED_ENV_PREFIXES = listOf(
        "DXVK_",
        "VKD3D_",
        "PROTON_",
        "WINE_",
        "FNA3D_",
    )

    private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /** Parses all per-AppID rules from the `891390` PICS AppInfo root [KeyValue]. */
    fun parseManifest(root: KeyValue): Map<Int, SteamPlayCompatRule> {
        if (root === KeyValue.INVALID) return emptyMap()
        val effectiveRoot = root["appinfo"].takeIf { it !== KeyValue.INVALID } ?: root
        val extended = effectiveRoot["extended"]

        val flagsByApp = LinkedHashMap<Int, LinkedHashSet<String>>()
        val envByApp = LinkedHashMap<Int, LinkedHashMap<String, String>>()

        fun collectConfigNode(parent: KeyValue) {
            if (parent === KeyValue.INVALID) return
            for (child in parent.children) {
                val appId = child.name?.toIntOrNull()?.takeIf { it > 0 }
                    ?: child["appid"].asInteger(0).takeIf { it > 0 }
                    ?: continue
                val cfg = child["config"].asString()
                    ?: child["compat_config"].asString()
                if (!cfg.isNullOrBlank() && !cfg.equals("none", ignoreCase = true)) {
                    val tokens = splitConfigTokens(cfg)
                    if (tokens.isNotEmpty()) {
                        flagsByApp.getOrPut(appId) { LinkedHashSet() }.addAll(tokens)
                    }
                }
                val envRaw = child["environment"].asString()
                if (!envRaw.isNullOrBlank()) {
                    val safeEnv = parsePortableEnvironment(envRaw)
                    if (safeEnv.isNotEmpty()) {
                        envByApp.getOrPut(appId) { LinkedHashMap() }.putAll(safeEnv)
                    }
                }
            }
        }

        // Real Valve 891390 layout: extended.app_compat_configs (plus fallback on app_mappings).
        collectConfigNode(extended["app_compat_configs"])
        collectConfigNode(effectiveRoot["app_compat_configs"])
        collectConfigNode(extended["app_mappings"])
        collectConfigNode(effectiveRoot["app_mappings"])

        val allAppIds = LinkedHashSet<Int>().apply {
            addAll(flagsByApp.keys)
            addAll(envByApp.keys)
        }
        val result = LinkedHashMap<Int, SteamPlayCompatRule>()
        for (appId in allAppIds) {
            val base = buildRule(appId, flagsByApp[appId].orEmpty())
            val extraEnv = envByApp[appId].orEmpty()
            val mergedEnv = LinkedHashMap(base.env).apply { putAll(extraEnv) }
            val rule = base.copy(env = mergedEnv)
            if (!rule.isEmpty) {
                result[appId] = rule
            }
        }
        return result
    }

    /** Translates a set of Steam Play `config` tokens into env vars and launch args. */
    fun buildRule(appId: Int, rawTokens: Collection<String>): SteamPlayCompatRule {
        val flags = LinkedHashSet<String>()
        val env = LinkedHashMap<String, String>()
        val args = ArrayList<String>()

        for (raw in rawTokens) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true)) continue
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.startsWith("cmdlineappend:")) {
                val arg = trimmed.substring("cmdlineappend:".length).trim()
                if (arg.isNotEmpty() && '\n' !in arg && '\r' !in arg && arg !in args) {
                    flags += lower
                    args += arg
                }
                continue
            }
            val mapped = FLAG_ENV_MAP[lower] ?: continue
            flags += lower
            env.putAll(mapped)
        }
        return SteamPlayCompatRule(appId = appId, flags = flags, env = env, args = args)
    }

    /**
     * Parses Valve's colon-separated `environment` field (`KEY=VALUE:KEY2=VALUE2`) while strictly
     * allowlisting portable Wine/DXVK/VKD3D/Proton variables and rejecting SteamOS/desktop-only
     * entries (`LD_LIBRARY_PATH`, `RADV_*`, `radv_*`, `DISABLE_GAMESCOPE_WSI`, `vk_x11_*`, `SteamDeck`).
     */
    internal fun parsePortableEnvironment(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in raw.split(':')) {
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0 || eq == trimmed.lastIndex) continue
            val key = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (!ENV_KEY_REGEX.matches(key) || value.isEmpty() || '$' in value || '\n' in value || '\r' in value) {
                continue
            }
            if (ALLOWED_ENV_PREFIXES.none { key.startsWith(it) }) continue
            out[key] = value
        }
        return out
    }

    private fun splitConfigTokens(raw: String): List<String> =
        raw.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
}
