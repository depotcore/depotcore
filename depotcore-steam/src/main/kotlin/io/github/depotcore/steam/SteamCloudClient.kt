package io.github.depotcore.steam

import android.util.Log
import com.google.protobuf.ByteString
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.protobufs.steamclient.Enums.ECloudStoragePersistState
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_BeginAppUploadBatch_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientCommitFileUpload_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientDeleteFile_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientFileDownload_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientGetAppQuotaUsage_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_CompleteAppUploadBatch_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetAppFileChangelist_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_GetClientEncryptionKey_Request
import `in`.dragonbra.javasteam.util.crypto.CryptoHelper
import io.github.depotcore.core.CloudRemoteChangelist
import io.github.depotcore.core.CloudRemoteFile
import io.github.depotcore.core.CloudStoragePersistState
import io.github.depotcore.core.SteamCloudPathMapper
import io.github.depotcore.core.SteamCloudQuota
import io.github.depotcore.core.SteamErrorCode
import io.github.depotcore.core.SteamException
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/** One file ready for upload in a Steam Cloud batch. */
data class CloudUploadPayload(
    val cloudPath: String,
    val brokerRelPath: String,
    val rawBytes: ByteArray,
    val rawSha1Hex: String,
    val timestampSec: Long,
)

/** Result of one committed Steam Cloud upload batch. */
data class CloudBatchUploadResult(
    val newChangeNumber: Long,
    val uploadedCount: Int,
    val deletedCount: Int,
    val bytesUploaded: Long,
)

/** Transport abstraction over Valve Steam Cloud Unified Service RPCs + presigned HTTP transfers. */
interface SteamCloudTransport {
    fun getAppFileChangelist(appId: Int): CloudRemoteChangelist

    fun getAppQuota(appId: Int): SteamCloudQuota?

    fun downloadFile(
        appId: Int,
        cloudPath: String,
        expectedSha1Hex: String,
        expectedRawSize: Long,
        isCancelled: () -> Boolean = { false },
    ): ByteArray

    fun uploadBatch(
        appId: Int,
        machineName: String,
        uploads: List<CloudUploadPayload>,
        deletes: List<String>,
        isCancelled: () -> Boolean = { false },
        onFileProgress: (
            (doneFiles: Int, totalFiles: Int, doneBytes: Long, totalBytes: Long, currentFile: String?) -> Unit
        )? = null,
    ): CloudBatchUploadResult
}

/**
 * Production Steam Cloud Batch API client built on JavaSteam `1.8.0`'s `Cloud` Unified Service
 * (`in.dragonbra.javasteam.rpc.service.Cloud`) and [SteamSessionManager]'s shared OkHttpClient.
 *
 * Guarantees:
 * - Supports raw, ZIP-compressed, GZIP-compressed, and AES-256 client-encrypted downloads uploaded
 *   by desktop Steam, verifying raw SHA-1 before returning bytes.
 * - Executes multi-block presigned uploads (supporting AWS S3, Azure Blob `explicit_body_data`,
 *   and Cloudflare/Akamai endpoints) using verified Steamworks `EHTTPMethod` ordinals (`3=POST`, `4=PUT`).
 * - Always closes an open batch in `finally` via `completeAppUploadBatchBlocking` so failures or
 *   cancellations never leave the user's app cloud batch locked on Valve's servers.
 */
class JavaSteamCloudTransport(private val sessionManager: SteamSessionManager) : SteamCloudTransport {
    private val encryptionKeyCache = ConcurrentHashMap<Long, ByteArray>()

    override fun getAppFileChangelist(appId: Int): CloudRemoteChangelist {
        val session = sessionManager.ensureLoggedIn()
        val req = CCloud_GetAppFileChangelist_Request.newBuilder()
            .setAppid(appId)
            .setSyncedChangeNumber(0L)
            .build()
        val resp = runCatching {
            session.cloudService.getAppFileChangelist(req).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.getOrElse { e -> throw mapRpcError("GetAppFileChangelist($appId)", e) }

        if (resp.result != EResult.OK) {
            throw SteamException(
                mapEResult(resp.result),
                "GetAppFileChangelist($appId) failed: ${resp.result}",
                retryable = resp.result != EResult.AccessDenied,
            )
        }
        val body = resp.body.build()
        val prefixes = body.pathPrefixesList
        val machines = body.machineNamesList
        val files = ArrayList<CloudRemoteFile>(body.filesCount)
        for (info in body.filesList) {
            val prefix = if (info.hasPathPrefixIndex() && info.pathPrefixIndex in prefixes.indices) {
                prefixes[info.pathPrefixIndex]
            } else {
                ""
            }
            val machine = if (info.hasMachineNameIndex() && info.machineNameIndex in machines.indices) {
                machines[info.machineNameIndex]
            } else {
                null
            }
            val combined = SteamCloudPathMapper.combineChangelistPath(prefix, info.fileName)
            val state = when (info.persistState) {
                ECloudStoragePersistState.k_ECloudStoragePersistStateDeleted -> CloudStoragePersistState.DELETED
                ECloudStoragePersistState.k_ECloudStoragePersistStateForgotten -> CloudStoragePersistState.FORGOTTEN
                else -> CloudStoragePersistState.PERSISTED
            }
            files += CloudRemoteFile(
                cloudPath = combined,
                sha1Hex = toHex(info.shaFile.toByteArray()),
                rawSize = info.rawFileSize.toLong() and 0xFFFFFFFFL,
                timestampSec = info.timeStamp,
                persistState = state,
                platformsMask = if (info.hasPlatformsToSync()) info.platformsToSync else CloudRemoteFile.PLATFORM_ALL,
                machineName = machine,
            )
        }
        return CloudRemoteChangelist(
            appId = appId,
            currentChangeNumber = body.currentChangeNumber,
            files = files,
        )
    }

    override fun getAppQuota(appId: Int): SteamCloudQuota? {
        val session = runCatching { sessionManager.ensureLoggedIn() }.getOrNull() ?: return null
        val req = CCloud_ClientGetAppQuotaUsage_Request.newBuilder().setAppid(appId).build()
        val resp = runCatching {
            session.cloudService.clientGetAppQuotaUsage(req).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.getOrNull() ?: return null
        if (resp.result != EResult.OK) return null
        val body = resp.body.build()
        return SteamCloudQuota(
            maxBytes = body.maxNumBytes,
            maxNumFiles = body.maxNumFiles,
        )
    }

    override fun downloadFile(
        appId: Int,
        cloudPath: String,
        expectedSha1Hex: String,
        expectedRawSize: Long,
        isCancelled: () -> Boolean,
    ): ByteArray {
        if (isCancelled()) throw CloudSyncCancelledException()
        val session = sessionManager.ensureLoggedIn()
        val req = CCloud_ClientFileDownload_Request.newBuilder()
            .setAppid(appId)
            .setFilename(cloudPath)
            .setRealm(1)
            .build()
        val resp = runCatching {
            session.cloudService.clientFileDownload(req).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.getOrElse { e -> throw mapRpcError("ClientFileDownload($appId,$cloudPath)", e) }

        if (resp.result != EResult.OK) {
            throw SteamException(
                mapEResult(resp.result),
                "ClientFileDownload($cloudPath) failed: ${resp.result}",
                retryable = true,
            )
        }
        val body = resp.body.build()
        val host = body.urlHost.orEmpty().trim()
        val path = body.urlPath.orEmpty()
        if (host.isEmpty() || path.isEmpty()) {
            throw SteamException(SteamErrorCode.NETWORK, "Empty download URL for $cloudPath", retryable = true)
        }
        val scheme = if (body.useHttps) "https" else "http"
        val normalizedPath = if (path.startsWith('/')) path else "/$path"
        val httpReqBuilder = Request.Builder().url("$scheme://$host$normalizedPath").get()
        for (hdr in body.requestHeadersList) {
            val name = hdr.name.orEmpty()
            val value = hdr.value.orEmpty()
            if (name.isNotEmpty()) httpReqBuilder.addHeader(name, value)
        }

        val wireBytes = session.httpClient.newCall(httpReqBuilder.build()).execute().use { httpResp ->
            if (!httpResp.isSuccessful) {
                throw SteamException(
                    SteamErrorCode.NETWORK,
                    "Cloud download HTTP ${httpResp.code} for $cloudPath",
                    retryable = httpResp.code >= 500 || httpResp.code == 429,
                )
            }
            val src = httpResp.body?.byteStream()
                ?: throw SteamException(SteamErrorCode.NETWORK, "Empty HTTP body for $cloudPath", retryable = true)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                if (isCancelled()) throw CloudSyncCancelledException()
                val n = src.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }

        val encKey = if (body.encrypted) fetchEncryptionKey(session) else null
        val respSha = body.shaFile.toByteArray().takeIf { it.isNotEmpty() }?.let(::toHex) ?: expectedSha1Hex
        val rawExpectedSize = if (body.rawFileSize > 0) body.rawFileSize.toLong() and 0xFFFFFFFFL else expectedRawSize
        val wireDeclaredSize = body.fileSize.toLong() and 0xFFFFFFFFL

        return decodeDownloadedPayload(
            wireBytes = wireBytes,
            encrypted = body.encrypted,
            encryptionKey = encKey,
            compressedHint = wireDeclaredSize > 0L && rawExpectedSize > 0L && wireDeclaredSize != rawExpectedSize,
            expectedSha1Hex = respSha,
            cloudPath = cloudPath,
        )
    }

    override fun uploadBatch(
        appId: Int,
        machineName: String,
        uploads: List<CloudUploadPayload>,
        deletes: List<String>,
        isCancelled: () -> Boolean,
        onFileProgress: (
            (doneFiles: Int, totalFiles: Int, doneBytes: Long, totalBytes: Long, currentFile: String?) -> Unit
        )?,
    ): CloudBatchUploadResult {
        if (uploads.isEmpty() && deletes.isEmpty()) {
            return CloudBatchUploadResult(0L, 0, 0, 0L)
        }
        val session = sessionManager.ensureLoggedIn()
        val batchReq = CCloud_BeginAppUploadBatch_Request.newBuilder()
            .setAppid(appId)
            .setMachineName(machineName)
            .addAllFilesToUpload(uploads.map { it.cloudPath })
            .addAllFilesToDelete(deletes)
            .setClientId(session.credentials.steamId64)
            .build()
        val batchResp = runCatching {
            session.cloudService.beginAppUploadBatch(batchReq).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.getOrElse { e -> throw mapRpcError("BeginAppUploadBatch($appId)", e) }

        if (batchResp.result != EResult.OK) {
            throw SteamException(
                mapEResult(batchResp.result),
                "BeginAppUploadBatch($appId) failed: ${batchResp.result}",
                retryable = batchResp.result != EResult.LimitExceeded && batchResp.result != EResult.AccessDenied,
            )
        }
        val batchBody = batchResp.body.build()
        val batchId = batchBody.batchId
        val newChangeNumber = batchBody.appChangeNumber

        var finalResult = EResult.Fail
        var uploadedCount = 0
        var deletedCount = 0
        var doneBytes = 0L
        val totalFiles = uploads.size + deletes.size
        val totalBytes = uploads.sumOf { it.rawBytes.size.toLong() }

        try {
            // 1. Explicit deletions first.
            for (delPath in deletes) {
                if (isCancelled()) throw CloudSyncCancelledException()
                val delReq = CCloud_ClientDeleteFile_Request.newBuilder()
                    .setAppid(appId)
                    .setFilename(delPath)
                    .setIsExplicitDelete(true)
                    .setUploadBatchId(batchId)
                    .build()
                val delResp = runCatching {
                    session.cloudService.clientDeleteFile(delReq).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
                }.getOrElse { e -> throw mapRpcError("ClientDeleteFile($delPath)", e) }
                if (delResp.result != EResult.OK && delResp.result != EResult.FileNotFound) {
                    throw SteamException(
                        mapEResult(delResp.result),
                        "ClientDeleteFile($delPath) failed: ${delResp.result}",
                        retryable = true,
                    )
                }
                deletedCount++
                onFileProgress?.invoke(uploadedCount + deletedCount, totalFiles, doneBytes, totalBytes, delPath)
            }

            // 2. Upload each file raw (fileSize == rawFileSize => universal PC/Deck compatibility).
            for (item in uploads) {
                if (isCancelled()) throw CloudSyncCancelledException()
                onFileProgress?.invoke(uploadedCount + deletedCount, totalFiles, doneBytes, totalBytes, item.cloudPath)
                uploadSingleFile(session, appId, batchId, item, isCancelled)
                uploadedCount++
                doneBytes += item.rawBytes.size.toLong()
                onFileProgress?.invoke(uploadedCount + deletedCount, totalFiles, doneBytes, totalBytes, item.cloudPath)
            }

            finalResult = EResult.OK
        } catch (c: CloudSyncCancelledException) {
            finalResult = EResult.Cancelled
            throw c
        } finally {
            // Always close the batch on Valve's server so the app never stays locked.
            runCatching {
                val completeReq = CCloud_CompleteAppUploadBatch_Request.newBuilder()
                    .setAppid(appId)
                    .setBatchId(batchId)
                    .setBatchEresult(finalResult.code())
                    .build()
                session.cloudService
                    .completeAppUploadBatchBlocking(completeReq)
                    .toFuture()
                    .get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
            }.onFailure { e ->
                Log.w(TAG, "CompleteAppUploadBatch($appId, batch=$batchId, res=$finalResult) failed: ${e.message}")
            }
        }

        return CloudBatchUploadResult(
            newChangeNumber = newChangeNumber,
            uploadedCount = uploadedCount,
            deletedCount = deletedCount,
            bytesUploaded = doneBytes,
        )
    }

    private fun uploadSingleFile(
        session: ActiveSteamSession,
        appId: Int,
        batchId: Long,
        item: CloudUploadPayload,
        isCancelled: () -> Boolean,
    ) {
        val shaBytes = hexToBytes(item.rawSha1Hex)
        val beginReq = CCloud_ClientBeginFileUpload_Request.newBuilder()
            .setAppid(appId)
            .setFileSize(item.rawBytes.size)
            .setRawFileSize(item.rawBytes.size)
            .setFileSha(ByteString.copyFrom(shaBytes))
            .setTimeStamp(item.timestampSec)
            .setFilename(item.cloudPath)
            .setPlatformsToSync(CloudRemoteFile.PLATFORM_ALL)
            .setCellId(session.cellId)
            .setCanEncrypt(false)
            .setIsSharedFile(false)
            .setUploadBatchId(batchId)
            .build()

        val beginResp = runCatching {
            session.cloudService.clientBeginFileUpload(beginReq).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.getOrElse { e -> throw mapRpcError("ClientBeginFileUpload(${item.cloudPath})", e) }

        if (beginResp.result != EResult.OK) {
            throw SteamException(
                mapEResult(beginResp.result),
                "ClientBeginFileUpload(${item.cloudPath}) failed: ${beginResp.result}",
                retryable = beginResp.result != EResult.LimitExceeded && beginResp.result != EResult.AccessDenied,
            )
        }
        val beginBody = beginResp.body.build()
        var transferOk = false
        try {
            for (block in beginBody.blockRequestsList) {
                if (isCancelled()) throw CloudSyncCancelledException()
                executeUploadBlock(session, block, item.rawBytes)
            }
            transferOk = true
        } finally {
            val commitReq = CCloud_ClientCommitFileUpload_Request.newBuilder()
                .setTransferSucceeded(transferOk)
                .setAppid(appId)
                .setFileSha(ByteString.copyFrom(shaBytes))
                .setFilename(item.cloudPath)
                .build()
            val commitResp = runCatching {
                session.cloudService.clientCommitFileUpload(commitReq).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
            }.getOrNull()
            if (transferOk &&
                (commitResp == null || commitResp.result != EResult.OK || !commitResp.body.fileCommitted)
            ) {
                throw SteamException(
                    SteamErrorCode.NETWORK,
                    "ClientCommitFileUpload(${item.cloudPath}) was not committed (${commitResp?.result})",
                    retryable = true,
                )
            }
        }
    }

    private fun executeUploadBlock(
        session: ActiveSteamSession,
        block:
        `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.ClientCloudFileUploadBlockDetails,
        payload: ByteArray,
    ) {
        val host = block.urlHost.orEmpty().trim()
        val path = block.urlPath.orEmpty()
        if (host.isEmpty() || path.isEmpty()) {
            throw SteamException(SteamErrorCode.NETWORK, "Empty upload block URL", retryable = true)
        }
        val scheme = if (block.useHttps) "https" else "http"
        val normalizedPath = if (path.startsWith('/')) path else "/$path"
        val method = steamHttpMethodName(block.httpMethod)

        val explicit = block.explicitBodyData?.toByteArray()
        val bodyBytes =
            if (explicit != null && explicit.isNotEmpty()) {
                explicit
            } else {
                val offset = block.blockOffset.toInt()
                val length = block.blockLength
                if (offset < 0 || length < 0 || offset + length > payload.size) {
                    throw SteamException(
                        SteamErrorCode.CORRUPT,
                        "Invalid cloud upload block range [$offset, +$length) for ${payload.size}B file",
                        retryable = false,
                    )
                }
                payload.copyOfRange(offset, offset + length)
            }

        var contentType: String? = null
        val reqBuilder = Request.Builder().url("$scheme://$host$normalizedPath")
        for (hdr in block.requestHeadersList) {
            val name = hdr.name.orEmpty()
            val value = hdr.value.orEmpty()
            if (name.isEmpty()) continue
            if (name.equals("Content-Type", ignoreCase = true)) {
                contentType = value
            } else if (!name.equals("Content-Length", ignoreCase = true)) {
                reqBuilder.addHeader(name, value)
            }
        }
        val requestBody = bodyBytes.toRequestBody(contentType?.toMediaTypeOrNull())
        reqBuilder.method(method, if (method == "GET" || method == "HEAD") null else requestBody)

        session.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw SteamException(
                    SteamErrorCode.NETWORK,
                    "Cloud block upload HTTP ${resp.code} ($method $host)",
                    retryable = resp.code >= 500 || resp.code == 429,
                )
            }
        }
    }

    private fun fetchEncryptionKey(session: ActiveSteamSession): ByteArray {
        val steamId = session.credentials.steamId64
        encryptionKeyCache[steamId]?.let { return it }
        val req = CCloud_GetClientEncryptionKey_Request.newBuilder().build()
        val resp = runCatching {
            session.cloudService.getClientEncryptionKey(req).toFuture().get(RPC_TIMEOUT_SEC, TimeUnit.SECONDS)
        }.getOrElse { e -> throw mapRpcError("GetClientEncryptionKey", e) }
        if (resp.result != EResult.OK) {
            throw SteamException(
                mapEResult(resp.result),
                "GetClientEncryptionKey failed: ${resp.result}",
                retryable = true,
            )
        }
        val key = resp.body.key.toByteArray()
        if (key.isEmpty()) {
            throw SteamException(SteamErrorCode.CORRUPT, "Empty Steam Cloud client encryption key", retryable = false)
        }
        encryptionKeyCache[steamId] = key
        return key
    }

    private fun mapRpcError(op: String, err: Throwable): SteamException {
        val root = SteamSessionManager.unwrapCause(err)
        if (root is SteamException) return root
        return SteamException(
            SteamErrorCode.NETWORK,
            "$op failed: ${root.message ?: root.javaClass.simpleName}",
            retryable = true,
            root,
        )
    }

    private fun mapEResult(res: EResult): SteamErrorCode = when (res) {
        EResult.AccessDenied, EResult.NotLoggedOn, EResult.InvalidLoginAuthCode -> SteamErrorCode.AUTH_REQUIRED
        EResult.LimitExceeded, EResult.DiskFull -> SteamErrorCode.STORAGE_FULL
        else -> SteamErrorCode.NETWORK
    }

    companion object {
        private const val TAG = "SteamCloudClient"
        private const val RPC_TIMEOUT_SEC = 30L
        private const val MAX_DECOMPRESSED_BYTES = 512L * 1024L * 1024L

        /** Maps Valve Steamworks `EHTTPMethod` integer values (`isteamhttp.h`) to HTTP verbs. */
        internal fun steamHttpMethodName(code: Int): String = when (code) {
            1 -> "GET"
            2 -> "HEAD"
            3 -> "POST"
            4 -> "PUT"
            5 -> "DELETE"
            6 -> "OPTIONS"
            7 -> "PATCH"
            else -> "PUT"
        }

        /**
         * Decrypts (if [encrypted]) and decompresses (ZIP or GZIP when compressed) a downloaded
         * Steam Cloud file, then verifies raw SHA-1 against [expectedSha1Hex].
         */
        internal fun decodeDownloadedPayload(
            wireBytes: ByteArray,
            encrypted: Boolean,
            encryptionKey: ByteArray?,
            compressedHint: Boolean,
            expectedSha1Hex: String,
            cloudPath: String,
        ): ByteArray {
            val decrypted =
                if (encrypted) {
                    val key = encryptionKey
                        ?: throw SteamException(
                            SteamErrorCode.CORRUPT,
                            "Missing encryption key for $cloudPath",
                            retryable = false,
                        )
                    try {
                        CryptoHelper.symmetricDecrypt(wireBytes, key)
                    } catch (e: Exception) {
                        throw SteamException(
                            SteamErrorCode.CORRUPT,
                            "Failed to decrypt cloud file $cloudPath",
                            retryable = false,
                            e,
                        )
                    }
                } else {
                    wireBytes
                }

            val raw =
                if (compressedHint && !sha1Hex(decrypted).equals(expectedSha1Hex, ignoreCase = true)) {
                    decompressIfNeeded(decrypted, cloudPath)
                } else {
                    decrypted
                }

            val actualSha = sha1Hex(raw)
            if (expectedSha1Hex.isNotEmpty() && !actualSha.equals(expectedSha1Hex, ignoreCase = true)) {
                throw SteamException(
                    SteamErrorCode.CORRUPT,
                    "Cloud file SHA-1 mismatch for $cloudPath (expected=$expectedSha1Hex actual=$actualSha)",
                    retryable = true,
                )
            }
            return raw
        }

        private fun decompressIfNeeded(bytes: ByteArray, cloudPath: String): ByteArray {
            // Single-entry ZIP (`PK\x03\x04`) — desktop Steam Cloud default compression container.
            if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
                bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()
            ) {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    val entry = zis.nextEntry
                        ?: throw SteamException(
                            SteamErrorCode.CORRUPT,
                            "Empty ZIP cloud payload for $cloudPath",
                            retryable = false,
                        )
                    return readBounded(zis, cloudPath)
                }
            }
            // GZIP (`1F 8B`).
            if (bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()) {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { gis ->
                    return readBounded(gis, cloudPath)
                }
            }
            return bytes
        }

        private fun readBounded(input: java.io.InputStream, cloudPath: String): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_DECOMPRESSED_BYTES) {
                    throw SteamException(
                        SteamErrorCode.CORRUPT,
                        "Cloud file $cloudPath exceeds decompression cap",
                        retryable = false,
                    )
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        fun sha1Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-1").digest(bytes))

        fun toHex(bytes: ByteArray): String {
            val hex = CharArray(bytes.size * 2)
            val alphabet = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                hex[i * 2] = alphabet[v ushr 4]
                hex[i * 2 + 1] = alphabet[v and 0x0F]
            }
            return String(hex)
        }

        internal fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim().lowercase(Locale.ROOT)
            require(clean.length % 2 == 0) { "Odd hex length: ${clean.length}" }
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}

/** Internal control-flow exception raised when the host cancels an in-flight cloud sync. */
class CloudSyncCancelledException : IOException("Cloud sync cancelled")
