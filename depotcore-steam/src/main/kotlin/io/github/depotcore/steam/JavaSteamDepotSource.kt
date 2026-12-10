package io.github.depotcore.steam

import android.util.Log
import `in`.dragonbra.javasteam.enums.EDepotFileFlag
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.steam.cdn.Server
import `in`.dragonbra.javasteam.types.ChunkData
import `in`.dragonbra.javasteam.types.DepotManifest
import `in`.dragonbra.javasteam.util.SteamKitWebRequestException
import io.github.depotcore.core.DepotChunkSpec
import io.github.depotcore.core.DepotDownloadPlan
import io.github.depotcore.core.DepotFilePlan
import io.github.depotcore.core.SteamChunkCodec
import io.github.depotcore.core.SteamDepotSource
import io.github.depotcore.core.SteamDepotSpec
import io.github.depotcore.core.SteamErrorCode
import io.github.depotcore.core.SteamException
import io.github.depotcore.core.SteamLaunchResolver
import io.github.depotcore.core.SteamManifestCache
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

private fun DepotChunkSpec.toJavaSteamChunk(): ChunkData =
    ChunkData(chunkIdSha1, checksumAdler32, offset, compressedLength, uncompressedLength)

/**
 * Production Steam CM + CDN implementation built on JavaSteam 1.8.0.
 *
 * Implements battle-tested SteamPipe CDN patterns:
 * - Fetches 32-byte depot key (`GetDepotDecryptionKey`) and distinguishes [SteamErrorCode.ACCESS_DENIED].
 * - Uses an explicit Manifest Request Code only when the manifest must come from the Steam CDN:
 *   locally cached manifests are parsed and used directly.
 * - Lazy `CDNAuthToken` retrieval (only requested on HTTP 401/403 and cached per `(depotId, host)`).
 * - Warm top-4 healthy lowest-load server rotation for keep-alive/HTTP2 socket reuse, with diverse
 *   CDN fallback on retries.
 * - Handles Valve's SteamPipe origin cold-chunk hydration window (35–50s of HTTP 503 across edges)
 *   up to 95s without quarantining healthy edge servers once >=3 edges return 503 for the same chunk.
 * - Works around JavaSteam 1.8.0's `downloadDepotChunkFuture` buffer-size bug on tiny chunks.
 */
class JavaSteamDepotSource(
    private val sessionManager: SteamSessionManager,
    private val manifestCache: SteamManifestCache? = null,
) : SteamDepotSource {
    private data class CachedAuthToken(val token: String, val expiresAtMs: Long)

    private data class ServerHealth(
        val penalty: Int = 0,
        val consecutiveFailures: Int = 0,
        val quarantineUntilMs: Long = 0L,
    )

    private val serverPoolLock = Any()
    private var cachedServers: List<Server> = emptyList()
    private var serversFetchedAtMs = 0L
    private val serverHealth = ConcurrentHashMap<String, ServerHealth>()
    private val authTokens = ConcurrentHashMap<Pair<Int, String>, CachedAuthToken>()
    private val authTokenLocks = ConcurrentHashMap<Pair<Int, String>, Any>()
    private val roundRobin = AtomicInteger(0)

    override fun beginDownload() = sessionManager.beginDownloadActivity()

    override fun endDownload() = sessionManager.endDownloadActivity()

    override fun resolveDepotPlan(depot: SteamDepotSpec, branchName: String): DepotDownloadPlan {
        var session = sessionManager.ensureLoggedIn()

        val keyJob = session.steamApps.getDepotDecryptionKey(depot.depotId, depot.sourceAppId)
        keyJob.timeout = CM_TIMEOUT_MS
        val keyCb = try {
            keyJob.toFuture().get(CM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            throw SteamException(
                SteamErrorCode.NETWORK,
                "getDepotDecryptionKey(${depot.depotId}) failed: ${e.message}",
                retryable = true,
                cause = e,
            )
        }

        if (keyCb.result != EResult.OK || keyCb.depotKey.isEmpty()) {
            val denied = keyCb.result == EResult.AccessDenied || keyCb.result == EResult.NoMatch
            throw SteamException(
                code = if (denied) SteamErrorCode.ACCESS_DENIED else SteamErrorCode.NETWORK,
                message = "Depot ${depot.depotId} key rejected: ${keyCb.result}",
                retryable = !denied,
            )
        }
        val depotKey = keyCb.depotKey

        // A manifest already in hand does not need an MRC: the code only authorizes the CDN GET.
        // Try the local cache before spending a CM round-trip on `getManifestRequestCode`.
        loadCachedManifest(depot, depotKey)?.let { return buildPlan(depot, depotKey, it) }

        val requestCode = try {
            runBlocking {
                withTimeout(CM_TIMEOUT_MS) {
                    session.steamContent.getManifestRequestCode(
                        depotId = depot.depotId,
                        appId = depot.sourceAppId,
                        manifestId = depot.manifestGid,
                        branch = branchName,
                        parentScope = this,
                    ).await()
                }
            }
        } catch (e: Exception) {
            throw SteamException(
                SteamErrorCode.NETWORK,
                "getManifestRequestCode(${depot.depotId}) failed: ${e.message}",
                retryable = true,
                cause = e,
            )
        }

        var servers = getOrderedServers(session, depot.sourceAppId)
        val triedHosts = HashSet<String>()
        var lastErr: Throwable? = null
        var refreshedPool = false
        for (attempt in 0 until MAX_MANIFEST_RETRIES) {
            if (attempt > 0) {
                session = sessionManager.ensureLoggedIn()
            }
            val server = pickServer(servers, triedHosts, preferredDifferentFrom = null, attempt = attempt)
                ?: run {
                    if (!refreshedPool) {
                        refreshedPool = true
                        servers = getOrderedServers(session, depot.sourceAppId, forceRefresh = true)
                        triedHosts.clear()
                    }
                    servers[attempt % servers.size]
                }
            val host = server.host.orEmpty()
            triedHosts += host
            var token = getCachedAuthToken(depot.depotId, host)
            var retriedWithAuth = false
            while (true) {
                try {
                    val manifest = session.cdnClient.downloadManifestFuture(
                        depotId = depot.depotId,
                        manifestId = depot.manifestGid,
                        manifestRequestCode = requestCode,
                        server = server,
                        depotKey = depotKey,
                        proxyServer = null,
                        cdnAuthToken = token,
                    ).get(MANIFEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)

                    // Persist the still-encrypted form before mutating names; a later install can
                    // then skip both the CM MRC and the CDN manifest GET.
                    saveCachedManifest(depot.depotId, depot.manifestGid, manifest)
                    if (manifest.filenamesEncrypted && !manifest.decryptFilenames(depotKey)) {
                        throw IOException("Failed to decrypt manifest filenames for depot ${depot.depotId}")
                    }
                    recordSuccess(server)
                    return buildPlan(depot, depotKey, manifest)
                } catch (e: Throwable) {
                    val root = SteamSessionManager.unwrapCause(e)
                    val httpCode = extractHttpStatus(root)
                    if ((httpCode == 401 || httpCode == 403) && !retriedWithAuth) {
                        retriedWithAuth = true
                        authTokens.remove(depot.depotId to host)
                        session = sessionManager.ensureLoggedIn()
                        token = fetchAuthToken(session, depot.sourceAppId, depot.depotId, server)
                        if (token != null) continue
                    }
                    lastErr = root
                    recordFailure(server, httpCode)
                    Log.w(
                        TAG,
                        "Manifest attempt ${attempt + 1}/$MAX_MANIFEST_RETRIES failed on $host " +
                            "(http=$httpCode): ${root.message}",
                    )
                    break
                }
            }
            if (attempt + 1 < MAX_MANIFEST_RETRIES) {
                Thread.sleep((200L shl attempt.coerceAtMost(3)).coerceAtMost(2_000L))
            }
        }

        throw SteamException(
            SteamErrorCode.NETWORK,
            "All CDN manifest attempts failed for depot ${depot.depotId}: ${lastErr?.message}",
            retryable = true,
            cause = lastErr,
        )
    }

    private fun saveCachedManifest(depotId: Int, manifestGid: Long, manifest: DepotManifest) {
        val cache = manifestCache ?: return
        runCatching {
            val out = ByteArrayOutputStream()
            manifest.serialize(out)
            cache.save(depotId, manifestGid, out.toByteArray())
        }
    }

    private fun loadCachedManifest(depot: SteamDepotSpec, depotKey: ByteArray): DepotManifest? {
        val cache = manifestCache ?: return null
        val cached = decodeCachedManifest(cache, depot.depotId, depot.manifestGid) ?: return null
        if (cached.filenamesEncrypted && !cached.decryptFilenames(depotKey)) {
            cache.remove(depot.depotId, depot.manifestGid)
            Log.w(TAG, "Discarding cached manifest ${depot.depotId}/${depot.manifestGid}: filename decrypt failed")
            return null
        }
        Log.i(TAG, "Using cached manifest for depot ${depot.depotId}/${depot.manifestGid} (MRC skipped)")
        return cached
    }

    private fun buildPlan(depot: SteamDepotSpec, depotKey: ByteArray, manifest: DepotManifest): DepotDownloadPlan {
        val files = ArrayList<DepotFilePlan>(manifest.files.size)
        for (f in manifest.files) {
            val clean = SteamLaunchResolver.sanitizeRelPath(f.fileName) ?: continue
            val isDir = f.flags.contains(EDepotFileFlag.Directory)
            val isSym = f.flags.contains(EDepotFileFlag.Symlink) || !f.linkTarget.isNullOrEmpty()
            files += DepotFilePlan(
                relPath = clean,
                isDirectory = isDir,
                isSymlink = isSym,
                totalSize = f.totalSize,
                sha1Hash = f.fileHash,
                chunks = f.chunks
                    .sortedBy { it.offset }
                    .map { c ->
                        DepotChunkSpec(
                            chunkIdSha1 = c.chunkID ?: ByteArray(0),
                            checksumAdler32 = c.checksum,
                            offset = c.offset,
                            compressedLength = c.compressedLength,
                            uncompressedLength = c.uncompressedLength,
                        )
                    },
            )
        }
        return DepotDownloadPlan(
            depotId = depot.depotId,
            sourceAppId = depot.sourceAppId,
            manifestGid = depot.manifestGid,
            depotKey = depotKey,
            totalUncompressedSize = manifest.totalUncompressedSize,
            files = files,
        )
    }

    override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec): ByteArray =
        downloadChunk(plan, chunk) { false }

    override fun downloadChunk(plan: DepotDownloadPlan, chunk: DepotChunkSpec, isCancelled: () -> Boolean): ByteArray {
        var session = sessionManager.ensureLoggedIn()
        val jsChunk = chunk.toJavaSteamChunk()
        var servers = getOrderedServers(session, plan.sourceAppId)
        val triedHosts = HashSet<String>()
        var lastFailedServer: Server? = null
        var lastErr: Throwable? = null
        var refreshedPool = false
        var consecutive503s = 0
        var non503Attempts = 0
        val startedAtMs = System.currentTimeMillis()
        var attempt = 0

        while (true) {
            checkNotCancelled(isCancelled)
            if (attempt > 0) {
                session = sessionManager.ensureLoggedIn()
            }
            var server = pickServer(servers, triedHosts, preferredDifferentFrom = lastFailedServer, attempt = attempt)
            if (server == null) {
                if (!refreshedPool) {
                    refreshedPool = true
                    servers = getOrderedServers(session, plan.sourceAppId, forceRefresh = true)
                    triedHosts.clear()
                    server = pickServer(
                        servers,
                        triedHosts,
                        preferredDifferentFrom = lastFailedServer,
                        attempt = attempt,
                    )
                }
                if (server == null) {
                    triedHosts.clear()
                    servers = getOrderedServers(session, plan.sourceAppId)
                    server = servers[attempt % servers.size]
                }
            }
            val host = server.host.orEmpty()
            triedHosts += host
            var token = getCachedAuthToken(plan.depotId, host)
            var retriedWithAuth = false

            while (true) {
                checkNotCancelled(isCancelled)
                // Workaround for JavaSteam 1.8.0 Client.downloadDepotChunkFuture bug: when depotKey != null
                // it mistakenly requires destination.size >= chunk.compressedLength, which exceeds
                // uncompressedLength on tiny chunks due to AES/VZip/VZstd framing overhead.
                val destination = ByteArray(maxOf(chunk.uncompressedLength, chunk.compressedLength))
                try {
                    val future = session.cdnClient.downloadDepotChunkFuture(
                        depotId = plan.depotId,
                        chunk = jsChunk,
                        server = server,
                        destination = destination,
                        depotKey = plan.depotKey,
                        proxyServer = null,
                        cdnAuthToken = token,
                    )
                    val written = awaitFutureCancellable(future, CHUNK_TIMEOUT_MS, isCancelled)

                    if (written != chunk.uncompressedLength) {
                        throw IOException("Unexpected decoded chunk length: $written != ${chunk.uncompressedLength}")
                    }
                    val payload = if (destination.size == written) destination else destination.copyOf(written)
                    if (chunk.chunkIdSha1.isEmpty()) throw IOException("Missing chunkID")
                    SteamChunkCodec.verifyUncompressed(payload, chunk.chunkIdSha1, chunk.checksumAdler32)
                    recordSuccess(server)
                    if (attempt > 0) {
                        val elapsedSec = (System.currentTimeMillis() - startedAtMs) / 1000.0
                        Log.i(
                            TAG,
                            "Chunk ${SteamChunkCodec.hex(
                                chunk.chunkIdSha1,
                            ).take(12)} recovered on attempt ${attempt + 1} " +
                                "via $host (${"%.1f".format(elapsedSec)}s, 503s=$consecutive503s)",
                        )
                    }
                    return payload
                } catch (e: Throwable) {
                    if (e is InterruptedException || e is CancellationException) throw e
                    checkNotCancelled(isCancelled)
                    val root = SteamSessionManager.unwrapCause(e)
                    val httpCode = extractHttpStatus(root)
                    if ((httpCode == 401 || httpCode == 403) && !retriedWithAuth) {
                        retriedWithAuth = true
                        authTokens.remove(plan.depotId to host)
                        session = sessionManager.ensureLoggedIn()
                        token = fetchAuthToken(session, plan.sourceAppId, plan.depotId, server)
                        if (token != null) continue
                    }
                    lastErr = root
                    lastFailedServer = server
                    attempt++

                    val isOriginThrottle = httpCode == 503 || httpCode == 429
                    if (isOriginThrottle) {
                        consecutive503s++
                        if (consecutive503s <= 2) {
                            recordFailure(server, httpCode)
                        }
                    } else {
                        consecutive503s = 0
                        non503Attempts++
                        recordFailure(server, httpCode)
                    }

                    val elapsedMs = System.currentTimeMillis() - startedAtMs
                    val canRetry = if (isOriginThrottle) {
                        attempt < MAX_503_RETRIES && elapsedMs < MAX_ORIGIN_503_WINDOW_MS
                    } else {
                        non503Attempts < MAX_CDN_RETRIES && attempt < MAX_503_RETRIES
                    }
                    if (!canRetry) {
                        val chunkIdHex = SteamChunkCodec.hex(chunk.chunkIdSha1)
                        throw IOException(
                            "Failed to download chunk $chunkIdHex after $attempt attempts " +
                                "(${elapsedMs / 1000}s): ${lastErr?.message}",
                            lastErr,
                        )
                    }

                    val backoffMs = when {
                        httpCode == 404 -> 0L
                        isOriginThrottle && consecutive503s >= 3 -> 4_500L
                        attempt == 1 -> 150L
                        else -> (250L shl (attempt - 1).coerceAtMost(4)).coerceAtMost(4_000L)
                    }
                    if (backoffMs > 0L) sleepCancellable(backoffMs, isCancelled)
                    session = sessionManager.ensureLoggedIn()
                    servers = getOrderedServers(session, plan.sourceAppId)
                    break
                }
            }
        }
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            throw CancellationException("Chunk download cancelled")
        }
    }

    private fun <T> awaitFutureCancellable(
        future: java.util.concurrent.CompletableFuture<T>,
        timeoutMs: Long,
        isCancelled: () -> Boolean,
    ): T {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                future.cancel(true)
                throw CancellationException("Chunk download cancelled")
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0L) {
                future.cancel(true)
                throw TimeoutException("Chunk download timed out after ${timeoutMs}ms")
            }
            val step = minOf(CANCEL_POLL_MS, remainingMs)
            try {
                return future.get(step, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Keep polling until deadline or cancellation.
            }
        }
    }

    private fun sleepCancellable(durationMs: Long, isCancelled: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMs)
        while (true) {
            checkNotCancelled(isCancelled)
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0L) return
            Thread.sleep(minOf(CANCEL_POLL_MS, remainingMs))
        }
    }

    private fun pickServer(
        ordered: List<Server>,
        triedHosts: Set<String>,
        preferredDifferentFrom: Server?,
        attempt: Int,
    ): Server? {
        if (ordered.isEmpty()) return null
        val now = System.currentTimeMillis()
        val healthy = ordered.filter { s ->
            val h = serverHealth[s.host.orEmpty()]
            h == null || now >= h.quarantineUntilMs
        }
        val pool = healthy.ifEmpty { return null }

        if (attempt == 0 && triedHosts.isEmpty()) {
            val activeCount = minOf(ACTIVE_SERVER_POOL_SIZE, pool.size)
            val idx = (roundRobin.getAndIncrement() and 0x7FFFFFFF) % activeCount
            return pool[idx]
        }

        val untried = pool.filter { it.host.orEmpty() !in triedHosts }
        if (untried.isEmpty()) return null

        if (preferredDifferentFrom != null) {
            val prevType = preferredDifferentFrom.type.orEmpty()
            val prevSource = preferredDifferentFrom.sourceId
            val prevPrefix = hostFamily(preferredDifferentFrom.host.orEmpty())
            val diffType = untried.firstOrNull { !it.type.equals(prevType, ignoreCase = true) }
            if (diffType != null && attempt >= 2) return diffType
            val diffSource = untried.firstOrNull {
                it.sourceId != prevSource && hostFamily(it.host.orEmpty()) != prevPrefix
            }
            if (diffSource != null) return diffSource
        }
        return untried.first()
    }

    private fun hostFamily(host: String): String {
        val dash = host.indexOf('-')
        return if (dash in 1 until host.length - 1 && host.startsWith("cache", ignoreCase = true)) {
            host.substring(dash + 1)
        } else {
            host
        }
    }

    private fun getOrderedServers(
        session: ActiveSteamSession,
        appId: Int,
        forceRefresh: Boolean = false,
    ): List<Server> {
        val now = System.currentTimeMillis()
        val raw = synchronized(serverPoolLock) {
            if (!forceRefresh && cachedServers.isNotEmpty() && now - serversFetchedAtMs < SERVER_POOL_TTL_MS) {
                cachedServers
            } else {
                val fetched = runBlocking {
                    withTimeout(CM_TIMEOUT_MS) {
                        session.steamContent.getServersForSteamPipe(
                            cellId = session.cellId.takeIf { it > 0 },
                            maxNumServers = 32,
                            parentScope = this,
                        ).await()
                    }
                }
                cachedServers = fetched
                serversFetchedAtMs = now
                val summary = fetched.take(8).joinToString { "${it.type}:${it.host}(load=${it.weightedLoad})" }
                Log.i(TAG, "Fetched ${fetched.size} SteamPipe servers (cell=${session.cellId}): $summary")
                fetched
            }
        }

        val eligible = raw.filter { s ->
            val typeOk = s.type.equals("SteamCache", ignoreCase = true) || s.type.equals("CDN", ignoreCase = true)
            val httpsOk = s.protocol == Server.ConnectionProtocol.HTTPS
            val appAllowed = s.allowedAppIds.isEmpty() || appId in s.allowedAppIds
            typeOk && httpsOk && appAllowed && !s.steamChinaOnly
        }.ifEmpty {
            raw.filter { it.protocol == Server.ConnectionProtocol.HTTPS }
        }

        if (eligible.isEmpty()) {
            throw SteamException(SteamErrorCode.NETWORK, "No HTTPS SteamPipe CDN servers available", retryable = true)
        }

        return eligible.sortedWith(
            compareBy<Server>(
                {
                    val h = serverHealth[it.host.orEmpty()]
                    if (h != null && now < h.quarantineUntilMs) 1 else 0
                },
                { serverHealth[it.host.orEmpty()]?.penalty ?: 0 },
                { it.weightedLoad },
            ),
        )
    }

    private fun getCachedAuthToken(depotId: Int, host: String): String? {
        if (host.isBlank()) return null
        val now = System.currentTimeMillis()
        return authTokens[depotId to host]?.takeIf { now < it.expiresAtMs - 60_000L }?.token
    }

    private fun fetchAuthToken(session: ActiveSteamSession, appId: Int, depotId: Int, server: Server): String? {
        val host = server.host?.takeIf { it.isNotBlank() } ?: return null
        val key = depotId to host
        val lock = authTokenLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            getCachedAuthToken(depotId, host)?.let { return it }
            return runCatching {
                val res = runBlocking {
                    withTimeout(CM_TIMEOUT_MS) {
                        session.steamContent.getCDNAuthToken(appId, depotId, host, parentScope = this).await()
                    }
                }
                if (res.result == EResult.OK && res.token.isNotBlank()) {
                    val now = System.currentTimeMillis()
                    val expMs = res.expiration?.time ?: (now + 10 * 60_000L)
                    authTokens[key] = CachedAuthToken(res.token, expMs)
                    res.token
                } else {
                    null
                }
            }.getOrNull()
        }
    }

    private fun recordSuccess(server: Server) {
        val host = server.host ?: return
        serverHealth.compute(host) { _, prev ->
            if (prev == null || (prev.penalty == 0 && prev.consecutiveFailures == 0 && prev.quarantineUntilMs == 0L)) {
                null
            } else {
                ServerHealth(
                    penalty = (prev.penalty - 1).coerceAtLeast(0),
                    consecutiveFailures = 0,
                    quarantineUntilMs = 0L,
                )
            }
        }
    }

    private fun recordFailure(server: Server, httpStatus: Int?) {
        val host = server.host ?: return
        val now = System.currentTimeMillis()
        serverHealth.compute(host) { _, prev ->
            val p = prev ?: ServerHealth()
            val consec = p.consecutiveFailures + 1
            val penaltyInc = when {
                httpStatus == 503 || httpStatus == 429 -> 5
                httpStatus != null && httpStatus >= 500 -> 4
                httpStatus == 404 -> 1
                else -> 2
            }
            val quarantineMs = when {
                httpStatus == 503 || httpStatus == 429 || (httpStatus != null && httpStatus >= 500) ->
                    (30_000L shl (consec - 1).coerceAtMost(2)).coerceAtMost(120_000L)
                httpStatus == 401 || httpStatus == 403 -> 60_000L
                httpStatus == 404 -> 0L
                else -> (15_000L shl (consec - 1).coerceAtMost(2)).coerceAtMost(60_000L)
            }
            ServerHealth(
                penalty = (p.penalty + penaltyInc).coerceAtMost(100),
                consecutiveFailures = consec,
                quarantineUntilMs = if (quarantineMs > 0L) now + quarantineMs else p.quarantineUntilMs,
            )
        }
    }

    private fun extractHttpStatus(t: Throwable): Int? {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is SteamKitWebRequestException && cur.statusCode > 0) return cur.statusCode
            val msg = cur.message
            if (msg != null) {
                val match = HTTP_CODE_REGEX.find(msg)
                if (match != null) return match.groupValues[1].toIntOrNull()
            }
            cur = cur.cause
        }
        return null
    }

    companion object {
        internal fun decodeCachedManifest(cache: SteamManifestCache, depotId: Int, manifestGid: Long): DepotManifest? {
            val raw = cache.load(depotId, manifestGid) ?: return null
            val manifest = runCatching { DepotManifest.deserialize(raw.bytes) }.getOrNull()
            if (manifest == null || manifest.depotID != depotId || manifest.manifestGID != manifestGid) {
                cache.remove(depotId, manifestGid)
                return null
            }
            return manifest
        }

        private const val TAG = "SteamDepotSource"
        private const val CM_TIMEOUT_MS = 45_000L
        private const val MANIFEST_TIMEOUT_MS = 30_000L
        private const val CHUNK_TIMEOUT_MS = 20_000L
        private const val SERVER_POOL_TTL_MS = 15 * 60_000L
        private const val ACTIVE_SERVER_POOL_SIZE = 4
        private const val MAX_MANIFEST_RETRIES = 8
        private const val MAX_CDN_RETRIES = 10
        private const val MAX_503_RETRIES = 24
        private const val MAX_ORIGIN_503_WINDOW_MS = 95_000L
        private const val CANCEL_POLL_MS = 200L

        internal fun parseHttpStatusFromMessage(message: String): Int? =
            HTTP_CODE_REGEX.find(message)?.groupValues?.get(1)?.toIntOrNull()

        private val HTTP_CODE_REGEX =
            Regex(
                """(?i)(?:HTTP(?:/\d(?:\.\d)?)?\s+|status(?:\s*code)?\s*[:=]\s*|response\s+code\s*[:=]?\s*|code\s*[:=]\s*)([45]\d{2})\b""",
            )
    }
}
