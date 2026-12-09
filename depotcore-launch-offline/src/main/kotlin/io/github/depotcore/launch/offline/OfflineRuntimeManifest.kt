package io.github.depotcore.launch.offline

import android.content.Context
import io.github.depotcore.core.SteamBinaryArch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Declarative specification for an on-device offline Steamworks runtime archive
 * (downloaded on demand, verified by pinned SHA-256, and extracted via a strict file allowlist).
 */
data class OfflineRuntimePack(
    val id: String,
    val tag: String,
    val urls: List<String>,
    val archiveSha256: String,
    val extractPrefix: String,
    val dirName: String,
    val loaderExeRel: String,
    val minExtractedFiles: Int,
    val requiredFiles: List<String>,
    val files: Set<String>,
    val loaderExe32Rel: String = DEFAULT_LOADER_EXE_32_REL,
    val extraDllsDirRel: String? = DEFAULT_EXTRA_DLLS_DIR_REL,
) {
    init {
        require(id.isNotBlank()) { "OfflineRuntimePack.id must not be blank" }
        require(tag.isNotBlank()) { "OfflineRuntimePack.tag must not be blank" }
        require(urls.isNotEmpty() && urls.all { it.isNotBlank() }) {
            "OfflineRuntimePack.urls must contain at least one non-blank URL"
        }
        require(SHA256_REGEX.matches(archiveSha256)) {
            "OfflineRuntimePack.archiveSha256 must be a 64-char hex digest"
        }
        require(dirName.isNotBlank() && !dirName.contains("..") && !dirName.startsWith("/")) {
            "OfflineRuntimePack.dirName must be a safe relative directory"
        }
        require(loaderExeRel.isNotBlank() && !loaderExeRel.contains("..")) {
            "OfflineRuntimePack.loaderExeRel must be a safe relative path"
        }
        require(loaderExe32Rel.isNotBlank() && !loaderExe32Rel.contains("..")) {
            "OfflineRuntimePack.loaderExe32Rel must be a safe relative path"
        }
        require(extraDllsDirRel == null || (!extraDllsDirRel.contains("..") && !extraDllsDirRel.startsWith("/"))) {
            "OfflineRuntimePack.extraDllsDirRel must be a safe relative directory"
        }
        require(files.isNotEmpty()) { "OfflineRuntimePack.files allowlist must not be empty" }
        require(minExtractedFiles in 1..files.size) {
            "OfflineRuntimePack.minExtractedFiles must be in 1..${files.size}"
        }
    }

    val stampRelPath: String get() = "$dirName/.ready"
    val stampValue: String get() = "$tag:$archiveSha256"

    /** Returns the loader executable relative path matching [arch]. */
    fun loaderExeRelFor(arch: SteamBinaryArch): String = when (arch) {
        SteamBinaryArch.X86 -> loaderExe32Rel
        SteamBinaryArch.X64 -> loaderExeRel
    }

    companion object {
        const val DEFAULT_LOADER_EXE_32_REL = "steamclient_loader_x86.exe"
        const val DEFAULT_EXTRA_DLLS_DIR_REL = "extra_dlls"
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
    }
}

/** Root JSON manifest bundled in `assets/depotcore-offline-runtimes.json`. */
data class OfflineRuntimeManifest(val schemaVersion: Int, val coldClient: OfflineRuntimePack) {
    companion object {
        const val DEFAULT_ASSET_PATH = "depotcore-offline-runtimes.json"

        fun loadDefault(context: Context, assetPath: String = DEFAULT_ASSET_PATH): OfflineRuntimeManifest =
            context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }

        fun parse(jsonText: String): OfflineRuntimeManifest {
            val root = JSONObject(jsonText)
            val schemaVersion = root.optInt("schemaVersion", 0)
            require(schemaVersion == 1) { "Unsupported offline runtime manifest schemaVersion: $schemaVersion" }
            val coldObj = root.getJSONObject("coldClient")
            return OfflineRuntimeManifest(
                schemaVersion = schemaVersion,
                coldClient = parsePack(coldObj),
            )
        }

        private fun parsePack(obj: JSONObject): OfflineRuntimePack = OfflineRuntimePack(
            id = obj.getString("id"),
            tag = obj.getString("tag"),
            urls = obj.getJSONArray("urls").toStringList(),
            archiveSha256 = obj.getString("archiveSha256"),
            extractPrefix = obj.optString("extractPrefix", ""),
            dirName = obj.getString("dirName"),
            loaderExeRel = obj.getString("loaderExeRel"),
            minExtractedFiles = obj.optInt("minExtractedFiles", 1),
            requiredFiles = obj.getJSONArray("requiredFiles").toStringList(),
            files = obj.getJSONArray("files").toStringList().toSet(),
            loaderExe32Rel = obj.optString("loaderExe32Rel", "").ifBlank {
                OfflineRuntimePack.DEFAULT_LOADER_EXE_32_REL
            },
            extraDllsDirRel = if (obj.has("extraDllsDirRel")) {
                obj.optString("extraDllsDirRel", "").trim().trim('/').takeIf { it.isNotEmpty() }
            } else {
                OfflineRuntimePack.DEFAULT_EXTRA_DLLS_DIR_REL
            },
        )

        private fun JSONArray.toStringList(): List<String> = List(length()) { getString(it) }
    }
}
