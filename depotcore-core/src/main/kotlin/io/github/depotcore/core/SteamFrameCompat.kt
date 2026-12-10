package io.github.depotcore.core

import java.util.Locale

/**
 * Shared parser helpers for Valve's Steam Frame ARM64 compatibility metadata
 * (`common.steam_frame_compatibility`) and input declarations (`common.controller_support`,
 * `extended.absolutemousecoordinates`).
 *
 * Note: `steam_frame_compatibility.configuration.tso_enable` defaults to `"0"` across Valve's
 * public AppInfo database (meaning "not forced on", NOT "verified safe to disable FEX TSO"), so
 * this helper intentionally never exposes a TSO-disable flag.
 */
object SteamFrameCompat {
    /** Maps `steam_frame_compatibility.category` (1/2/3) to [SteamCompatTier]. */
    fun parseCategory(raw: Int): SteamCompatTier = when (raw) {
        1 -> SteamCompatTier.UNSUPPORTED
        2 -> SteamCompatTier.PLAYABLE
        3 -> SteamCompatTier.VERIFIED
        else -> SteamCompatTier.UNKNOWN
    }

    /**
     * Maps `common.controller_support` from an AppInfo document (`"full"` / `"partial"` / absent).
     * Steam omits this field for mouse-and-keyboard-only games, so absent maps to [SteamControllerSupport.NONE].
     */
    fun parseControllerSupport(raw: String?): SteamControllerSupport = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "full" -> SteamControllerSupport.FULL
        "partial" -> SteamControllerSupport.PARTIAL
        else -> SteamControllerSupport.NONE
    }

    /** Recommends direct/absolute touch input for pointer-driven or mouse-only titles. */
    fun preferDirectTouch(absoluteMouseCoordinates: Boolean, controllerSupport: SteamControllerSupport): Boolean =
        absoluteMouseCoordinates || controllerSupport == SteamControllerSupport.NONE

    /**
     * Returns `"Anti-Cheat"` when a `category == 1` compatibility block explicitly reports an
     * unsupported anti-cheat configuration.
     */
    fun detectAntiCheatFromTokens(category: Int, tokens: Iterable<String>): String? {
        if (category != 1) return null
        for (raw in tokens) {
            val token = raw.lowercase(Locale.ROOT)
            if ("anticheat" in token && "unsupported" in token) {
                return "Anti-Cheat"
            }
        }
        return null
    }

    /**
     * Converts non-passing (`display == 2` unsupported / `display == 3` caveat) Steam Frame test
     * tokens into a concise human-readable note (at most 2 phrases separated by `" · "`).
     * Passing tokens (`display == 4`) are omitted so Verified badges stay clean.
     */
    fun summarizeTestTokens(tests: List<Pair<Int, String>>): String? {
        val notes = LinkedHashSet<String>()
        for ((display, rawToken) in tests) {
            if (display != 2 && display != 3) continue
            formatToken(rawToken)?.let { notes += it }
            if (notes.size >= 2) break
        }
        return notes.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun formatToken(raw: String): String? {
        val t = raw.lowercase(Locale.ROOT)
        return when {
            "unsupportedanticheat" in t -> "Anti-cheat unsupported"
            "unsupportedgraphicsperformance" in t -> "Heavy graphics load"
            "defaultconfigurationisnotperformant" in t -> "Lower graphics settings recommended"
            "steamosdoesnotsupport" in t -> "Unsupported on Proton / ARM64"
            "vrrequiresheadset" in t -> "Requires VR headset"
            "unsupportedgameorfeature" in t -> "Unsupported feature"
            "interfacetextisnotlegible" in t -> "Small interface text"
            "manualkeyboard" in t || "automaticallyinvokeskeyboard" in t -> "Manual on-screen keyboard needed"
            "launcher" in t -> "Launcher needs touch/pointer"
            "controllerglyphsdonotmatch" in t -> "Non-standard button prompts"
            "controllerconfignotfullyfunctional" in t -> "Partial controller controls"
            "activeinternetconnection" in t -> "Requires internet connection"
            "externalcontrollersnotsupported" in t -> "External controller quirk"
            else -> null
        }
    }
}
