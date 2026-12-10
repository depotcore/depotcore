package io.github.depotcore.core

/** Pure Kotlin chunk descriptor decoupled from any transport or protocol SDK. */
data class DepotChunkSpec(
    val chunkIdSha1: ByteArray,
    val checksumAdler32: Int,
    val offset: Long,
    val compressedLength: Int,
    val uncompressedLength: Int,
)

/** Resolved manifest file plan ready to be materialized through a [DepotFileSink]. */
data class DepotFilePlan(
    val relPath: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val totalSize: Long,
    val sha1Hash: ByteArray,
    val chunks: List<DepotChunkSpec>,
)

/** Resolved manifest & depot decryption context for a single depot. */
data class DepotDownloadPlan(
    val depotId: Int,
    val sourceAppId: Int,
    val manifestGid: Long,
    val depotKey: ByteArray,
    val totalUncompressedSize: Long,
    val files: List<DepotFilePlan>,
)

/**
 * Transport-agnostic abstraction over manifest and chunk retrieval.
 *
 * Implementations may back this with authenticated Steam CM/CDN sessions, anonymous/offline
 * mirrors, or deterministic JVM test doubles without coupling [SteamDepotDownloader] to any
 * account or network stack.
 */
interface SteamDepotSource {
    fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String): DepotDownloadPlan
    fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec): ByteArray
    fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec, isCancelled: () -> Boolean): ByteArray =
        downloadChunk(plan, chunk)
    fun beginDownload() {}
    fun endDownload() {}
}
