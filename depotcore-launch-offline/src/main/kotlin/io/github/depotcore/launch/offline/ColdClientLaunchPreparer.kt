package io.github.depotcore.launch.offline

import android.content.Context
import build.amphora.plugin.FileBroker
import build.amphora.plugin.LaunchEnvVar
import build.amphora.plugin.LaunchPlan
import build.amphora.plugin.LaunchPrepareRequest
import io.github.depotcore.core.SteamBinaryArch
import io.github.depotcore.core.SteamLaunchResolver

/** Offline player identity exposed to the game through `configs.user.ini`. */
data class OfflineSteamIdentity(
    val accountName: String = DEFAULT_ACCOUNT_NAME,
    val steamId64: Long = DEFAULT_OFFLINE_STEAM_ID,
) {
    companion object {
        const val DEFAULT_ACCOUNT_NAME = "Player"
        const val DEFAULT_OFFLINE_STEAM_ID = 76561197960287930L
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
                accountName = identity.accountName.ifBlank { OfflineSteamIdentity.DEFAULT_ACCOUNT_NAME },
                steamId64 = identity.steamId64.takeIf { it > 0L } ?: OfflineSteamIdentity.DEFAULT_OFFLINE_STEAM_ID,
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
