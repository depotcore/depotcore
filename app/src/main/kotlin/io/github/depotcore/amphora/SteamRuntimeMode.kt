package io.github.depotcore.amphora

import android.content.Context

/**
 * Runtime strategy used when Amphora invokes `prepareLaunch` for a Steam game.
 */
enum class SteamRuntimeMode(val prefValue: String) {
    /**
     * Headless genuine Valve `steamclient64.dll` (202601) driven by `dockhost-x86_64.exe`
     * (125hz/madeira-dock) without `steam.exe` / CEF. Supports real ownership, SteamStub,
     * online multiplayer, cloud saves, achievements, and offline ticket caching.
     */
    ONLINE_DOCKHOST("dockhost"),

    /**
     * Lightweight offline Steamworks runtime (`gbe_fork` `ColdClientLoader`).
     * Zero network calls, minimal RAM, zero modification to game files on disk.
     */
    OFFLINE_COLDCLIENT("coldclient"),

    /**
     * Launch the game executable directly with no Steam client or Steamworks runtime.
     */
    DIRECT("direct"),
    ;

    companion object {
        fun fromPref(value: String?): SteamRuntimeMode =
            entries.firstOrNull { it.prefValue == value } ?: ONLINE_DOCKHOST
    }
}

/** Persists the user's selected [SteamRuntimeMode] inside DepotCore's private preferences. */
class SteamRuntimePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var mode: SteamRuntimeMode
        get() = SteamRuntimeMode.fromPref(prefs.getString(KEY_MODE, null))
        set(value) {
            prefs.edit().putString(KEY_MODE, value.prefValue).apply()
        }

    var spoofOverlayEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPOOF_OVERLAY, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SPOOF_OVERLAY, value).apply()
        }

    var overlaySpoofAppIds: Set<Int>
        get() = prefs.getStringSet(KEY_SPOOF_OVERLAY_APP_IDS, emptySet())
            .orEmpty()
            .mapNotNull { it.toIntOrNull()?.takeIf { id -> id > 0 } }
            .toSet()
        set(value) {
            prefs.edit()
                .putStringSet(KEY_SPOOF_OVERLAY_APP_IDS, value.filter { it > 0 }.map { it.toString() }.toSet())
                .apply()
        }

    fun shouldSpoofOverlay(appId: Int): Boolean = spoofOverlayEnabled || appId in overlaySpoofAppIds

    companion object {
        private const val PREFS_NAME = "steam_runtime_prefs"
        private const val KEY_MODE = "runtime_mode"
        private const val KEY_SPOOF_OVERLAY = "offline_spoof_overlay"
        private const val KEY_SPOOF_OVERLAY_APP_IDS = "offline_spoof_overlay_app_ids"
    }
}
