package io.github.depotcore.launch.offline

import android.content.Context
import build.amphora.plugin.FileBroker
import build.amphora.plugin.LaunchEnvVar
import build.amphora.plugin.LaunchPlan
import build.amphora.plugin.LaunchPrepareRequest
import io.github.depotcore.core.SteamBinaryArch
import io.github.depotcore.core.SteamLaunchResolver
import java.security.SecureRandom

/** Offline player identity exposed to the game through `configs.user.ini`. */
data class OfflineSteamIdentity(
    val accountName: String = DEFAULT_ACCOUNT_NAME,
    val steamId64: Long = DEFAULT_OFFLINE_STEAM_ID,
) {
    companion object {
        const val DEFAULT_ACCOUNT_NAME = "Player"

        /** Valve Individual Public SteamID64 base (`0x0110000100000000L`). */
        const val INDIVIDUAL_STEAM_ID64_BASE = 76561197960265728L

        /** Minimum valid Individual SteamID64 (`accountId = 1`). */
        const val MIN_INDIVIDUAL_STEAM_ID64 = INDIVIDUAL_STEAM_ID64_BASE + 1L

        /** Maximum valid Individual SteamID64 (`accountId = 0xFFFFFFFF`). */
        const val MAX_INDIVIDUAL_STEAM_ID64 = INDIVIDUAL_STEAM_ID64_BASE + 0xFFFFFFFFL

        /** Classic Goldberg / Steam SDK placeholder SteamID64 (`accountId = 22202`). */
        const val DEFAULT_OFFLINE_STEAM_ID = 76561197960287930L

        const val MAX_ACCOUNT_NAME_LENGTH = 64

        private const val RANDOM_ACCOUNT_ID_MIN = 100_000_000L
        private const val RANDOM_ACCOUNT_ID_SPAN = 1_900_000_000L
        private val defaultRandom = SecureRandom()

        /** Returns true when [id] is a valid Steam Public Individual SteamID64. */
        fun isValidSteamId64(id: Long): Boolean = id in MIN_INDIVIDUAL_STEAM_ID64..MAX_INDIVIDUAL_STEAM_ID64

        /** Parses a trimmed 17-digit Individual SteamID64, or null when empty/invalid. */
        fun parseSteamId64(raw: String?): Long? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || !trimmed.all(Char::isDigit)) return null
            return trimmed.toLongOrNull()?.takeIf(::isValidSteamId64)
        }

        /** Converts a valid Individual SteamID64 to its 32-bit Steam3 account ID. */
        fun toSteam3AccountId(steamId64: Long): Long {
            require(isValidSteamId64(steamId64)) { "Not a valid Individual SteamID64: $steamId64" }
            return steamId64 - INDIVIDUAL_STEAM_ID64_BASE
        }

        /** Normalizes a user-supplied offline player name, returning null when empty. */
        fun sanitizeAccountName(raw: String?): String? {
            val cleaned = raw
                .orEmpty()
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace('\u0000', ' ')
                .filterNot(Char::isISOControl)
                .trim()
                .take(MAX_ACCOUNT_NAME_LENGTH)
            return cleaned.takeIf { it.isNotEmpty() }
        }

        /** Generates a random valid Individual SteamID64 outside Valve's low placeholder IDs. */
        fun randomOfflineSteamId64(random: SecureRandom = defaultRandom): Long {
            val offset = (random.nextLong() and Long.MAX_VALUE) % RANDOM_ACCOUNT_ID_SPAN
            return INDIVIDUAL_STEAM_ID64_BASE + RANDOM_ACCOUNT_ID_MIN + offset
        }
    }
}

/**
 * Account-free `prepareLaunch` helper for Amphora Plugin Protocol v1.1 plugins using
 * `gbe_fork` `ColdClientLoader`.
 *
 * Performs zero network calls once provisioned, zero registry mutations, and zero modifications to
 * files inside the game directory.
 */
class ColdClientLaunchPreparer(
    private val provisioner: ColdClientProvisioner,
    private val identityProvider: () -> OfflineSteamIdentity = { OfflineSteamIdentity() },
) {
    constructor(
        context: Context,
        pack: OfflineRuntimePack = OfflineRuntimeManifest.loadDefault(context.applicationContext).coldClient,
        identityProvider: () -> OfflineSteamIdentity = { OfflineSteamIdentity() },
    ) : this(ColdClientProvisioner(context, pack), identityProvider)

    fun prepare(
        appId: Int,
        req: LaunchPrepareRequest,
        runtimeDir: FileBroker,
        entitledDlcs: Map<Int, String> = emptyMap(),
        spoofOverlayEnabled: Boolean = false,
        loaderArch: SteamBinaryArch = SteamBinaryArch.X64,
        injectStubPatch: Boolean = true,
    ): LaunchPlan {
        require(appId > 0) { "appId must be positive: $appId" }
        provisioner.ensureInstalled(runtimeDir)

        val identity = identityProvider()
        val language = SteamLaunchResolver.steamLanguageForLocale(req.locale)
        val gameDosDir = req.gameDosDir.trimEnd('\\')
        val exeWinRel = req.exeRelPath.trimStart('/').replace('/', '\\')
        val workWinRel = req.workingDirRel?.trimStart('/')?.replace('/', '\\').orEmpty()
        val exeFullDos = "$gameDosDir\\$exeWinRel"
        val runDirDos = if (workWinRel.isEmpty()) gameDosDir else "$gameDosDir\\$workWinRel"

        val base = provisioner.pack.dirName
        val extraDirRel = provisioner.pack.extraDllsDirRel?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
        val dllsToInjectFolder = if (injectStubPatch && extraDirRel != null &&
            hasExtraStubDll(runtimeDir, base, extraDirRel, loaderArch)
        ) {
            extraDirRel
        } else {
            ""
        }
        ColdClientProvisioner.writeText(
            runtimeDir,
            "$base/ColdClientLoader.ini",
            buildColdClientIni(
                appId = appId,
                exeDosPath = exeFullDos,
                runDirDosPath = runDirDos,
                dllsToInjectFolder = dllsToInjectFolder,
            ),
        )
        ColdClientProvisioner.writeText(runtimeDir, "$base/steam_settings/steam_appid.txt", "$appId\n")
        ColdClientProvisioner.writeText(
            runtimeDir,
            "$base/steam_settings/configs.user.ini",
            buildGbeUserIni(
                accountName = OfflineSteamIdentity.sanitizeAccountName(identity.accountName)
                    ?: OfflineSteamIdentity.DEFAULT_ACCOUNT_NAME,
                steamId64 = identity.steamId64.takeIf(OfflineSteamIdentity::isValidSteamId64)
                    ?: OfflineSteamIdentity.DEFAULT_OFFLINE_STEAM_ID,
                language = language,
            ),
        )
        ColdClientProvisioner.writeText(
            runtimeDir,
            "$base/steam_settings/configs.app.ini",
            buildGbeAppIni(entitledDlcs),
        )
        val overlayMarkerPath = "$base/steam_settings/auto_send_invite.txt"
        if (spoofOverlayEnabled) {
            // Non-empty placeholder ID makes gbe_fork report IsOverlayEnabled() == true without
            // injecting graphics hooks or auto-sending LAN invites to any real friend.
            ColdClientProvisioner.writeText(runtimeDir, overlayMarkerPath, OVERLAY_SPOOF_PLACEHOLDER)
        } else if (runtimeDir.stat(overlayMarkerPath) != null) {
            runCatching { runtimeDir.delete(overlayMarkerPath, recursive = false) }
        }

        val chosenLoaderRel = provisioner.pack.loaderExeRelFor(loaderArch)
        val loaderRel = if (runtimeDir.stat("$base/$chosenLoaderRel") != null) {
            chosenLoaderRel
        } else {
            provisioner.pack.loaderExeRel
        }

        return LaunchPlan().apply {
            executableBase = LaunchPlan.BASE_RUNTIME
            executableRelPath = "$base/$loaderRel"
            workingDirBase = LaunchPlan.BASE_RUNTIME
            workingDirRelPath = base
            env = listOf(
                envVar("SteamAppId", appId.toString()),
                envVar("SteamGameId", appId.toString()),
            )
        }
    }

    private fun hasExtraStubDll(
        runtimeDir: FileBroker,
        base: String,
        extraDirRel: String,
        loaderArch: SteamBinaryArch,
    ): Boolean {
        val preferred = when (loaderArch) {
            SteamBinaryArch.X86 -> "$base/$extraDirRel/steamclient_extra_x86.dll"
            SteamBinaryArch.X64 -> "$base/$extraDirRel/steamclient_extra_x64.dll"
        }
        return runtimeDir.stat(preferred) != null ||
            runtimeDir.stat("$base/$extraDirRel/steamclient_extra_x64.dll") != null ||
            runtimeDir.stat("$base/$extraDirRel/steamclient_extra_x86.dll") != null
    }

    companion object {
        fun buildColdClientIni(
            appId: Int,
            exeDosPath: String,
            runDirDosPath: String,
            dllsToInjectFolder: String = "",
        ): String = buildString {
            val cleanExtraDir = dllsToInjectFolder.replace('\n', ' ').replace('\r', ' ').trim()
            appendLine("[SteamClient]")
            appendLine("Exe=$exeDosPath")
            appendLine("ExeRunDir=$runDirDosPath")
            appendLine("ExeCommandLine=")
            appendLine("AppId=$appId")
            appendLine("SteamClientDll=steamclient.dll")
            appendLine("SteamClient64Dll=steamclient64.dll")
            appendLine()
            appendLine("[Injection]")
            appendLine("ForceInjectSteamClient=0")
            appendLine("ForceInjectGameOverlayRenderer=0")
            appendLine("DllsToInjectFolder=$cleanExtraDir")
            appendLine("IgnoreInjectionError=1")
            appendLine("IgnoreLoaderArchDifference=1")
            appendLine()
            appendLine("[Persistence]")
            appendLine("Mode=0")
            appendLine()
            appendLine("[Debug]")
            appendLine("ResumeByDebugger=0")
        }

        fun buildGbeUserIni(accountName: String, steamId64: Long, language: String): String = buildString {
            appendLine("[user::general]")
            appendLine("account_name=${accountName.replace('\n', ' ').replace('\r', ' ')}")
            appendLine("account_steamid=$steamId64")
            appendLine("language=$language")
        }

        fun buildGbeAppIni(entitledDlcs: Map<Int, String> = emptyMap()): String = buildString {
            appendLine("[app::dlcs]")
            appendLine("unlock_all=0")
            for ((dlcId, rawName) in entitledDlcs.entries.sortedBy { it.key }) {
                if (dlcId <= 0) continue
                val cleanName = rawName.replace('\n', ' ').replace('\r', ' ').trim().ifEmpty { "DLC $dlcId" }
                appendLine("$dlcId=$cleanName")
            }
        }

        internal const val OVERLAY_SPOOF_PLACEHOLDER = "0\n"

        private fun envVar(name: String, value: String): LaunchEnvVar = LaunchEnvVar().apply {
            this.name = name
            this.value = value
            this.redacted = false
        }
    }
}
