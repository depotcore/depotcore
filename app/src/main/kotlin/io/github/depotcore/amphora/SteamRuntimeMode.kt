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

    companion object {
        private const val PREFS_NAME = "steam_runtime_prefs"
        private const val KEY_MODE = "runtime_mode"
    }
}
