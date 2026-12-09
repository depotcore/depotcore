package io.github.depotcore.amphora

import android.util.Log
import build.amphora.plugin.FileBroker
import build.amphora.plugin.LaunchEnvVar
import build.amphora.plugin.LaunchPlan
import build.amphora.plugin.LaunchPrepareRequest
import build.amphora.plugin.LaunchRegEntry
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import build.amphora.plugin.pluginError
import io.github.depotcore.core.SteamGameRecord
import io.github.depotcore.core.SteamLaunchResolver
import io.github.depotcore.steam.CredentialVault
import io.github.depotcore.steam.SteamCatalogRepository
import io.github.depotcore.steam.SteamCredentials
import io.github.depotcore.steam.SteamSessionManager
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Prepares per-launch Steam runtime state for Amphora's `prepareLaunch` hook in either:
 * - [SteamRuntimeMode.ONLINE_DOCKHOST]: Headless genuine Valve `steamclient64.dll` via `dockhost-x86_64.exe`
 * - [SteamRuntimeMode.OFFLINE_COLDCLIENT]: Lightweight offline `gbe_fork` `ColdClientLoader`
 * - [SteamRuntimeMode.DIRECT]: Direct launch (`null`)
 */
internal class SteamLaunchPreparer(
    private val prefs: SteamRuntimePrefs,
    private val provisioner: SteamRuntimeProvisioner,
    private val vault: CredentialVault,
    private val sessionManager: SteamSessionManager,
    private val catalog: SteamCatalogRepository,
) {
    fun prepare(req: LaunchPrepareRequest, runtimeDir: FileBroker, sessionDir: FileBroker): LaunchPlan? {
        val appId = req.sourceGameId?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        return when (prefs.mode) {
            SteamRuntimeMode.DIRECT -> null
            SteamRuntimeMode.OFFLINE_COLDCLIENT -> prepareColdClient(appId, req, runtimeDir)
            SteamRuntimeMode.ONLINE_DOCKHOST -> prepareDockhost(appId, req, runtimeDir, sessionDir)
        }
    }

    private fun prepareColdClient(appId: Int, req: LaunchPrepareRequest, runtimeDir: FileBroker): LaunchPlan {
        provisioner.ensureColdClient(runtimeDir)
        val creds = vault.load()
        val language = SteamLaunchResolver.steamLanguageForLocale(req.locale)
        val gameDosDir = req.gameDosDir.trimEnd('\\')
        val exeWinRel = req.exeRelPath.trimStart('/').replace('/', '\\')
        val workWinRel = req.workingDirRel?.trimStart('/')?.replace('/', '\\').orEmpty()
        val exeFullDos = "$gameDosDir\\$exeWinRel"
        val runDirDos = if (workWinRel.isEmpty()) gameDosDir else "$gameDosDir\\$workWinRel"

        val base = SteamRuntimeProvisioner.COLDCLIENT_DIR
        SteamRuntimeProvisioner.writeText(
            runtimeDir,
            "$base/ColdClientLoader.ini",
            buildColdClientIni(appId = appId, exeDosPath = exeFullDos, runDirDosPath = runDirDos),
        )
        SteamRuntimeProvisioner.writeText(runtimeDir, "$base/steam_settings/steam_appid.txt", "$appId\n")
        SteamRuntimeProvisioner.writeText(
            runtimeDir,
            "$base/steam_settings/configs.user.ini",
            buildGbeUserIni(
                accountName = creds?.displayName ?: "Player",
                steamId64 = creds?.steamId64?.takeIf { it > 0L } ?: DEFAULT_OFFLINE_STEAM_ID,
                language = language,
            ),
        )
        SteamRuntimeProvisioner.writeText(
            runtimeDir,
            "$base/steam_settings/configs.app.ini",
            "[app::dlcs]\nunlock_all=0\n",
        )

        return LaunchPlan().apply {
            executableBase = LaunchPlan.BASE_RUNTIME
            executableRelPath = "$base/steamclient_loader_x64.exe"
            workingDirBase = LaunchPlan.BASE_RUNTIME
            workingDirRelPath = base
            env = listOf(
                envVar("SteamAppId", appId.toString()),
                envVar("SteamGameId", appId.toString()),
            )
        }
    }

    private fun prepareDockhost(
        appId: Int,
        req: LaunchPrepareRequest,
        runtimeDir: FileBroker,
        sessionDir: FileBroker,
    ): LaunchPlan {
        val creds = vault.load()
            ?: throw PluginException(
                pluginError(PluginError.CODE_NEEDS_SETUP, "Sign in to Steam before launching in online mode"),
            )
        if (creds.steamId64 <= 0L || creds.refreshToken.isBlank()) {
            throw PluginException(
                pluginError(PluginError.CODE_NEEDS_SETUP, "Stored Steam session is incomplete; please sign in again"),
            )
        }

        provisioner.ensureValveSteam(runtimeDir)

        // Proactively disconnect JavaSteam CM so Valve's steamclient64.dll does not hit LogonSessionReplaced.
        sessionManager.disconnectForGameLaunch()

        val cachedGame = catalog.getCachedGame(appId)
        val launchOptionKey = resolveLaunchOptionKey(cachedGame, req.exeRelPath)
        val language = SteamLaunchResolver.steamLanguageForLocale(req.locale)

        val runtimeDos = req.runtimeDosDir.trimEnd('\\')
        val sessionDos = req.sessionDosDir.trimEnd('\\')
        val steamRootDos = "$runtimeDos\\${SteamRuntimeProvisioner.VALVE_DIR}"
        val libraryRootDos = "$sessionDos\\library"
        val expectedInstallDos = "$libraryRootDos\\steamapps\\common\\$appId"

        // 1. Write one-shot MDOCK001 auth handoff into ephemeral sessionDir (deleted on open by dockhost
        //    and wiped on session end by Amphora).
        val authBytes = encodeMdockAuth(
            steamId64 = creds.steamId64,
            appId = appId,
            accountName = creds.accountName,
            refreshToken = creds.refreshToken,
        )
        try {
            SteamRuntimeProvisioner.writeBytes(sessionDir, AUTH_FILE_REL, authBytes)
        } finally {
            authBytes.fill(0)
        }

        val valveDir = SteamRuntimeProvisioner.VALVE_DIR
        try {
            // 2. Write appmanifest_<appId>.acf into sessionDir/library/steamapps/
            val acf = buildAppManifestAcf(
                appId = appId,
                gameName = cachedGame?.title ?: "App $appId",
                installDir = appId.toString(),
                buildToken = req.buildToken,
                lastOwnerSteamId = creds.steamId64,
                language = language,
            )
            SteamRuntimeProvisioner.writeText(sessionDir, "library/steamapps/appmanifest_$appId.acf", acf)

            // 3. Write libraryfolders.vdf into both steamapps/ and config/ inside runtimeDir/valve-steam/
            val vdf = buildLibraryFoldersVdf(
                primaryRootDos = steamRootDos,
                sessionLibraryDos = libraryRootDos,
                appId = appId,
            )
            SteamRuntimeProvisioner.writeText(runtimeDir, "$valveDir/steamapps/libraryfolders.vdf", vdf)
            SteamRuntimeProvisioner.writeText(runtimeDir, "$valveDir/config/libraryfolders.vdf", vdf)
        } catch (t: Throwable) {
            runCatching { sessionDir.delete(AUTH_FILE_REL, recursive = false) }
            throw t
        }

        Log.i(TAG, "Prepared dockhost launch for appId=$appId option=$launchOptionKey")

        return LaunchPlan().apply {
            executableBase = LaunchPlan.BASE_RUNTIME
            executableRelPath = "$valveDir/dockhost-x86_64.exe"
            workingDirBase = LaunchPlan.BASE_RUNTIME
            workingDirRelPath = valveDir
            sessionGameDirLinkRel = "library/steamapps/common/$appId"
            env = listOf(
                envVar("MADEIRA_STEAM_HOST_PROBE", "1"),
                envVar("MADEIRA_STEAM_HOST_SESSION", "1"),
                envVar("MADEIRA_STEAM_HOST_LOGIN", "1"),
                envVar("MADEIRA_STEAM_HOST_LAUNCH", "1"),
                envVar("MADEIRA_STEAM_HOST_APPID", appId.toString()),
                envVar("MADEIRA_STEAM_HOST_LAUNCH_OPTION", launchOptionKey.toString()),
                envVar("MADEIRA_STEAM_HOST_CLIENT_DIR", steamRootDos),
                envVar("MADEIRA_STEAM_HOST_EXPECTED_INSTALL", expectedInstallDos),
                envVar("MADEIRA_STEAM_HOST_LOG", "$steamRootDos\\dockhost.log"),
                envVar("MADEIRA_DOCK_AUTH_FILE", "$sessionDos\\$AUTH_FILE_REL", redacted = true),
                envVar("SteamAppId", appId.toString()),
                envVar("SteamGameId", appId.toString()),
            )
            registryEntries = listOf(
                regSz(LaunchRegEntry.HIVE_HKCU, """Software\Valve\Steam""", "SteamPath", steamRootDos),
                regSz(
                    LaunchRegEntry.HIVE_HKCU,
                    """Software\Valve\Steam""",
                    "SteamExe",
                    "$steamRootDos\\dockhost-x86_64.exe",
                ),
                regSz(
                    LaunchRegEntry.HIVE_HKCU,
                    """Software\Valve\Steam\ActiveProcess""",
                    "SteamClientDll",
                    "$steamRootDos\\steamclient.dll",
                ),
                regSz(
                    LaunchRegEntry.HIVE_HKCU,
                    """Software\Valve\Steam\ActiveProcess""",
                    "SteamClientDll64",
                    "$steamRootDos\\steamclient64.dll",
                ),
                regSz(LaunchRegEntry.HIVE_HKCU, """Software\Valve\Steam\ActiveProcess""", "Universe", "Public"),
                regDword(LaunchRegEntry.HIVE_HKCU, """Software\Valve\Steam\ActiveProcess""", "pid", 0),
                regDword(LaunchRegEntry.HIVE_HKCU, """Software\Valve\Steam\ActiveProcess""", "ActiveUser", 0),
                regSz(LaunchRegEntry.HIVE_HKLM, """Software\Wow6432Node\Valve\Steam""", "InstallPath", steamRootDos),
                regDword(LaunchRegEntry.HIVE_HKLM, """Software\Wow6432Node\Valve\Steam""", "SteamPID", 0),
                regSz(LaunchRegEntry.HIVE_HKLM, """Software\Valve\Steam""", "InstallPath", steamRootDos),
            )
        }
    }

    private fun resolveLaunchOptionKey(game: SteamGameRecord?, exeRelPath: String?): Int {
        if (game == null || game.launchEntries.isEmpty()) return 0
        val clean = exeRelPath?.replace('\\', '/')?.trimStart('/')?.lowercase().orEmpty()
        if (clean.isNotEmpty()) {
            val matched = game.launchEntries.firstOrNull {
                it.exeRelPath.replace('\\', '/').trimStart('/').lowercase() == clean
            }
            if (matched != null) return matched.launchOptionKey.coerceAtLeast(0)
        }
        return game.launchEntries.first().launchOptionKey.coerceAtLeast(0)
    }

    companion object {
        private const val TAG = "SteamLaunchPrep"
        private const val AUTH_FILE_REL = "auth.bin"
        private const val DEFAULT_OFFLINE_STEAM_ID = 76561197960287930L
        private val MDOCK_MAGIC = "MDOCK001".toByteArray(Charsets.US_ASCII)

        private fun envVar(name: String, value: String, redacted: Boolean = false): LaunchEnvVar =
            LaunchEnvVar().apply {
                this.name = name
                this.value = value
                this.redacted = redacted
            }

        private fun regSz(hive: Int, keyPath: String, valueName: String, value: String): LaunchRegEntry =
            LaunchRegEntry().apply {
                this.hive = hive
                this.keyPath = keyPath
                this.valueName = valueName
                this.valueType = LaunchRegEntry.TYPE_SZ
                this.stringValue = value
            }

        private fun regDword(hive: Int, keyPath: String, valueName: String, value: Int): LaunchRegEntry =
            LaunchRegEntry().apply {
                this.hive = hive
                this.keyPath = keyPath
                this.valueName = valueName
                this.valueType = LaunchRegEntry.TYPE_DWORD
                this.dwordValue = value
            }

        /**
         * Encodes the `MDOCK001` binary handoff format consumed by `madeira-dock/src/auth.c`:
         * 8B magic + 8B LE steamId64 + 4B LE appId + 2B LE nameLen + 2B LE tokenLen + name + token.
         */
        internal fun encodeMdockAuth(
            steamId64: Long,
            appId: Int,
            accountName: String,
            refreshToken: String,
        ): ByteArray {
            val nameBytes = accountName.toByteArray(Charsets.US_ASCII)
            val tokenBytes = refreshToken.toByteArray(Charsets.US_ASCII)
            require(nameBytes.size in 1..64) { "Invalid Steam account name length: ${nameBytes.size}" }
            require(tokenBytes.size in 1..8192) { "Invalid Steam refresh token length: ${tokenBytes.size}" }
            val out = ByteArrayOutputStream(24 + nameBytes.size + tokenBytes.size)
            out.write(MDOCK_MAGIC)
            val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(steamId64)
                .putInt(appId)
                .putShort(nameBytes.size.toShort())
                .putShort(tokenBytes.size.toShort())
                .array()
            out.write(header)
            out.write(nameBytes)
            out.write(tokenBytes)
            return out.toByteArray()
        }

        internal fun buildColdClientIni(appId: Int, exeDosPath: String, runDirDosPath: String): String = buildString {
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
            appendLine("DllsToInjectFolder=")
            appendLine("IgnoreInjectionError=1")
            appendLine("IgnoreLoaderArchDifference=1")
            appendLine()
            appendLine("[Persistence]")
            appendLine("Mode=0")
            appendLine()
            appendLine("[Debug]")
            appendLine("ResumeByDebugger=0")
        }

        internal fun buildGbeUserIni(accountName: String, steamId64: Long, language: String): String = buildString {
            appendLine("[user::general]")
            appendLine("account_name=${accountName.replace('\n', ' ').replace('\r', ' ')}")
            appendLine("account_steamid=$steamId64")
            appendLine("language=$language")
        }

        internal fun buildAppManifestAcf(
            appId: Int,
            gameName: String,
            installDir: String,
            buildToken: String?,
            lastOwnerSteamId: Long,
            language: String,
        ): String {
            val buildId = parseBuildId(buildToken)
            val depots = SteamLaunchResolver.parseInstalledManifests(buildToken)
            return buildString {
                appendLine("\"AppState\"")
                appendLine("{")
                appendLine("\t\"appid\"\t\t\"$appId\"")
                appendLine("\t\"Universe\"\t\t\"1\"")
                appendLine("\t\"name\"\t\t\"${escapeVdf(gameName)}\"")
                appendLine("\t\"StateFlags\"\t\t\"4\"")
                appendLine("\t\"installdir\"\t\t\"${escapeVdf(installDir)}\"")
                appendLine("\t\"LastUpdated\"\t\t\"${System.currentTimeMillis() / 1000L}\"")
                appendLine("\t\"SizeOnDisk\"\t\t\"0\"")
                appendLine("\t\"StagingSize\"\t\t\"0\"")
                appendLine("\t\"buildid\"\t\t\"${escapeVdf(buildId)}\"")
                appendLine("\t\"LastOwner\"\t\t\"$lastOwnerSteamId\"")
                appendLine("\t\"UpdateResult\"\t\t\"0\"")
                appendLine("\t\"BytesToDownload\"\t\t\"0\"")
                appendLine("\t\"BytesDownloaded\"\t\t\"0\"")
                appendLine("\t\"BytesToStage\"\t\t\"0\"")
                appendLine("\t\"BytesStaged\"\t\t\"0\"")
                appendLine("\t\"AutoUpdateBehavior\"\t\t\"1\"")
                appendLine("\t\"AllowOtherDownloadsWhileRunning\"\t\t\"0\"")
                appendLine("\t\"ScheduledAutoUpdate\"\t\t\"0\"")
                appendLine("\t\"InstalledDepots\"")
                appendLine("\t{")
                for ((depotId, manifest) in depots) {
                    appendLine("\t\t\"$depotId\"")
                    appendLine("\t\t{")
                    appendLine("\t\t\t\"manifest\"\t\t\"${manifest.toULong()}\"")
                    appendLine("\t\t}")
                }
                appendLine("\t}")
                appendLine("\t\"UserConfig\"")
                appendLine("\t{")
                appendLine("\t\t\"language\"\t\t\"${escapeVdf(language)}\"")
                appendLine("\t}")
                appendLine("}")
            }
        }

        internal fun buildLibraryFoldersVdf(primaryRootDos: String, sessionLibraryDos: String, appId: Int): String =
            buildString {
                appendLine("\"libraryfolders\"")
                appendLine("{")
                appendLine("\t\"0\"")
                appendLine("\t{")
                appendLine("\t\t\"path\"\t\t\"${escapeVdf(primaryRootDos)}\"")
                appendLine("\t\t\"label\"\t\t\"\"")
                appendLine("\t\t\"contentid\"\t\t\"1\"")
                appendLine("\t\t\"totalsize\"\t\t\"0\"")
                appendLine("\t\t\"update_clean_bytes_tally\"\t\t\"0\"")
                appendLine("\t\t\"time_last_update_verified\"\t\t\"0\"")
                appendLine("\t\t\"apps\"")
                appendLine("\t\t{")
                appendLine("\t\t}")
                appendLine("\t}")
                appendLine("\t\"1\"")
                appendLine("\t{")
                appendLine("\t\t\"path\"\t\t\"${escapeVdf(sessionLibraryDos)}\"")
                appendLine("\t\t\"label\"\t\t\"\"")
                appendLine("\t\t\"contentid\"\t\t\"2\"")
                appendLine("\t\t\"totalsize\"\t\t\"0\"")
                appendLine("\t\t\"update_clean_bytes_tally\"\t\t\"0\"")
                appendLine("\t\t\"time_last_update_verified\"\t\t\"0\"")
                appendLine("\t\t\"apps\"")
                appendLine("\t\t{")
                appendLine("\t\t\t\"$appId\"\t\t\"0\"")
                appendLine("\t\t}")
                appendLine("\t}")
                appendLine("}")
            }

        internal fun parseBuildId(buildToken: String?): String {
            if (buildToken.isNullOrBlank()) return "0"
            val prefix = buildToken.substringBefore(';').trim()
            return if (prefix.startsWith("b:")) prefix.removePrefix("b:").ifBlank { "0" } else "0"
        }

        internal fun escapeVdf(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
    }
}
