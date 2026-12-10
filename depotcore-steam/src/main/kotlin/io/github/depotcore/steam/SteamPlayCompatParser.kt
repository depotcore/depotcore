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
 * Pure Kotlin parser for Valve's `Steam Play 2.0 Manifests` PICS AppInfo (`appId = 891390`).
 *
 * Valve marks `891390` as `ownersonly` (included in free Sub 0 for every logged-in Steam account),
 * so DepotCore fetches it strictly on-device inside the user's authenticated CM session and caches
 * it in [SteamPicsCache].
 *
 * Translates official `compat_config` tokens (comma-separated flags under `app_mappings.<appid>`
 * or `config_overrides.<appid>`) into Wine/Proton environment variables and launch arguments.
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
        "nomfdxgiman" to mapOf("WINE_DO_NOT_CREATE_DXGI_DEVICE_MANAGER" to "1"),
        "nohardwarescheduling" to mapOf("WINE_DISABLE_HARDWARE_SCHEDULING" to "1"),
        "fnad3d11" to mapOf("FNA3D_FORCE_DRIVER" to "D3D11"),
    )

    /** Parses all per-AppID rules from the `891390` PICS AppInfo root [KeyValue]. */
    fun parseManifest(root: KeyValue): Map<Int, SteamPlayCompatRule> {
        if (root === KeyValue.INVALID) return emptyMap()
        val rawFlagsByApp = LinkedHashMap<Int, LinkedHashSet<String>>()

        fun collectConfigNode(parent: KeyValue) {
            if (parent === KeyValue.INVALID) return
            for (child in parent.children) {
                val appId = child.name?.toIntOrNull()?.takeIf { it > 0 } ?: continue
                val cfg = child["config"].asString()
                    ?: child["compat_config"].asString()
                    ?: continue
                val tokens = splitTokens(cfg)
                if (tokens.isNotEmpty()) {
                    rawFlagsByApp.getOrPut(appId) { LinkedHashSet() }.addAll(tokens)
                }
            }
        }

        // Valve structures 891390 under app_mappings (directly or under common/extended/appinfo).
        collectConfigNode(root["app_mappings"])
        collectConfigNode(root["config_overrides"])
        collectConfigNode(root["common"]["app_mappings"])
        collectConfigNode(root["extended"]["app_mappings"])

        val result = LinkedHashMap<Int, SteamPlayCompatRule>()
        for ((appId, tokens) in rawFlagsByApp) {
            val rule = buildRule(appId, tokens)
            if (!rule.isEmpty) {
                result[appId] = rule
            }
        }
        return result
    }

    /** Translates a set of Steam Play `compat_config` tokens into env vars and launch args. */
    fun buildRule(appId: Int, rawTokens: Collection<String>): SteamPlayCompatRule {
        val flags = LinkedHashSet<String>()
        val env = LinkedHashMap<String, String>()
        val args = ArrayList<String>()

        for (raw in rawTokens) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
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

    private fun splitTokens(raw: String): List<String> =
        raw.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
}
