package io.github.depotcore.amphora

import android.content.Context
import android.content.SharedPreferences
import io.github.depotcore.launch.offline.OfflineSteamIdentity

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
class SteamRuntimePrefs private constructor(
    private val prefs: SharedPreferences?,
    private var inMemoryMode: SteamRuntimeMode = SteamRuntimeMode.ONLINE_DOCKHOST,
    private var inMemoryCustomSteamId64: Long? = null,
    private var inMemoryCustomAccountName: String? = null,
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    var mode: SteamRuntimeMode
        get() = prefs?.let { SteamRuntimeMode.fromPref(it.getString(KEY_MODE, null)) } ?: inMemoryMode
        set(value) {
            if (prefs != null) {
                prefs.edit().putString(KEY_MODE, value.prefValue).apply()
            } else {
                inMemoryMode = value
            }
        }

    var spoofOverlayEnabled: Boolean
        get() = prefs?.getBoolean(KEY_SPOOF_OVERLAY, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SPOOF_OVERLAY, value)?.apply()
        }

    var overlaySpoofAppIds: Set<Int>
        get() = prefs?.getStringSet(KEY_SPOOF_OVERLAY_APP_IDS, emptySet())
            .orEmpty()
            .mapNotNull { it.toIntOrNull()?.takeIf { id -> id > 0 } }
            .toSet()
        set(value) {
            prefs?.edit()
                ?.putStringSet(KEY_SPOOF_OVERLAY_APP_IDS, value.filter { it > 0 }.map { it.toString() }.toSet())
                ?.apply()
        }

    fun shouldSpoofOverlay(appId: Int): Boolean = spoofOverlayEnabled || appId in overlaySpoofAppIds

    /** Optional custom SteamID64 override for `OFFLINE_COLDCLIENT`; null follows the signed-in account. */
    var customOfflineSteamId64: Long?
        get() = (prefs?.getLong(KEY_CUSTOM_OFFLINE_STEAM_ID64, 0L) ?: inMemoryCustomSteamId64 ?: 0L)
            .takeIf(OfflineSteamIdentity::isValidSteamId64)
        set(value) {
            val valid = value?.takeIf(OfflineSteamIdentity::isValidSteamId64)
            if (prefs != null) {
                prefs.edit().apply {
                    if (valid != null) {
                        putLong(KEY_CUSTOM_OFFLINE_STEAM_ID64, valid)
                    } else {
                        remove(KEY_CUSTOM_OFFLINE_STEAM_ID64)
                    }
                }.apply()
            } else {
                inMemoryCustomSteamId64 = valid
            }
        }

    /** Optional custom nickname override for `OFFLINE_COLDCLIENT`; null follows the signed-in account. */
    var customOfflineAccountName: String?
        get() = OfflineSteamIdentity.sanitizeAccountName(
            prefs?.getString(KEY_CUSTOM_OFFLINE_ACCOUNT_NAME, null) ?: inMemoryCustomAccountName,
        )
        set(value) {
            val clean = OfflineSteamIdentity.sanitizeAccountName(value)
            if (prefs != null) {
                prefs.edit().apply {
                    if (clean != null) {
                        putString(KEY_CUSTOM_OFFLINE_ACCOUNT_NAME, clean)
                    } else {
                        remove(KEY_CUSTOM_OFFLINE_ACCOUNT_NAME)
                    }
                }.apply()
            } else {
                inMemoryCustomAccountName = clean
            }
        }

    fun resolveOfflineIdentity(signedInName: String?, signedInSteamId64: Long?): OfflineSteamIdentity =
        OfflineSteamIdentity(
            accountName = customOfflineAccountName
                ?: OfflineSteamIdentity.sanitizeAccountName(signedInName)
                ?: OfflineSteamIdentity.DEFAULT_ACCOUNT_NAME,
            steamId64 = customOfflineSteamId64
                ?: signedInSteamId64?.takeIf(OfflineSteamIdentity::isValidSteamId64)
                ?: OfflineSteamIdentity.DEFAULT_OFFLINE_STEAM_ID,
        )

    /**
     * True when `OFFLINE_COLDCLIENT` is pinned to a custom SteamID64 that differs from the
     * signed-in Steam account, which would misalign `{64BitSteamID}` cloud save paths.
     */
    fun hasOfflineSteamIdMismatch(signedInSteamId64: Long?): Boolean {
        val custom = customOfflineSteamId64 ?: return false
        val signedIn = signedInSteamId64?.takeIf(OfflineSteamIdentity::isValidSteamId64) ?: return false
        return mode == SteamRuntimeMode.OFFLINE_COLDCLIENT && custom != signedIn
    }

    companion object {
        private const val PREFS_NAME = "steam_runtime_prefs"
        private const val KEY_MODE = "runtime_mode"
        private const val KEY_SPOOF_OVERLAY = "offline_spoof_overlay"
        private const val KEY_SPOOF_OVERLAY_APP_IDS = "offline_spoof_overlay_app_ids"
        private const val KEY_CUSTOM_OFFLINE_STEAM_ID64 = "offline_custom_steam_id64"
        private const val KEY_CUSTOM_OFFLINE_ACCOUNT_NAME = "offline_custom_account_name"

        internal fun forTesting(
            mode: SteamRuntimeMode = SteamRuntimeMode.ONLINE_DOCKHOST,
            customOfflineSteamId64: Long? = null,
            customOfflineAccountName: String? = null,
        ): SteamRuntimePrefs = SteamRuntimePrefs(
            prefs = null,
            inMemoryMode = mode,
            inMemoryCustomSteamId64 = customOfflineSteamId64,
            inMemoryCustomAccountName = customOfflineAccountName,
        )
    }
}
