package io.github.depotcore.steam

import android.os.Build
import android.util.Base64
import android.util.Log
import `in`.dragonbra.javasteam.enums.EOSType
import `in`.dragonbra.javasteam.enums.EResult
import `in`.dragonbra.javasteam.networking.steam3.ProtocolTypes
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.CAuthentication_RefreshToken_Revoke_Request
import `in`.dragonbra.javasteam.protobufs.steamclient.SteammessagesAuthSteamclient.EAuthTokenPlatformType
import `in`.dragonbra.javasteam.rpc.service.Authentication
import `in`.dragonbra.javasteam.rpc.service.Cloud
import `in`.dragonbra.javasteam.rpc.service.Player
import `in`.dragonbra.javasteam.steam.authentication.AuthPollResult
import `in`.dragonbra.javasteam.steam.authentication.AuthSessionDetails
import `in`.dragonbra.javasteam.steam.authentication.AuthenticationException
import `in`.dragonbra.javasteam.steam.authentication.IAuthenticator
import `in`.dragonbra.javasteam.steam.authentication.IChallengeUrlChanged
import `in`.dragonbra.javasteam.steam.authentication.QrAuthSession
import `in`.dragonbra.javasteam.steam.discovery.FileServerListProvider
import `in`.dragonbra.javasteam.steam.handlers.steamapps.License
import `in`.dragonbra.javasteam.steam.handlers.steamapps.SteamApps
import `in`.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback
import `in`.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent
import `in`.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages
import `in`.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails
import `in`.dragonbra.javasteam.steam.handlers.steamuser.SteamUser
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOffCallback
import `in`.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import `in`.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback
import `in`.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback
import `in`.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration
import io.github.depotcore.core.SteamErrorCode
import io.github.depotcore.core.SteamException
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.EnumSet
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import `in`.dragonbra.javasteam.steam.cdn.Client as CdnClient

/** Snapshot of an active, logged-in Steam CM session. */
data class ActiveSteamSession(
    val client: SteamClient,
    val steamApps: SteamApps,
    val steamContent: SteamContent,
    val playerService: Player,
    val cloudService: Cloud,
    val httpClient: OkHttpClient,
    val cdnClient: CdnClient,
    val credentials: SteamCredentials,
    val cellId: Int,
)

/**
 * Manages the process-wide JavaSteam CM connection, single-flight login, license snapshot, and
 * shared [CdnClient].
 *
 * Community engineering safeguards:
 * - Installs upstream BouncyCastle via [SteamCryptoInit] (appended, preserving Conscrypt/Keystore).
 * - Configures a high-concurrency [OkHttpClient] (`maxRequests=64`, `maxRequestsPerHost=16`,
 *   24-connection pool, 15s read timeout) for fast, stall-resistant SteamPipe CDN transfers.
 * - Keeps one long-lived [CdnClient] bound to the active [SteamClient] and never calls `close()`
 *   on it prematurely (which would shut down SteamClient's shared OkHttpClient dispatcher).
 * - Guards against double-logon races, ignores self-eviction `LogonSessionReplaced` within 15s,
 *   and refuses to auto-reconnect in a tug-of-war when evicted by another real Steam client.
 * - Tracks [activeDownloads] so background PICS refreshes pause while depot transfers are active.
 */
class SteamSessionManager(
    private val vault: CredentialVault,
    private val cmCacheFile: File,
    private val deviceNamePrefix: String = "DepotCore",
) {
    private val stateLock = Any()
    private val authThreadSeq = AtomicInteger(0)

    // Dedicated pool for interactive QR / credentials auth so blocking poll waits never stall
    // switching between QR and password login or refreshing a QR challenge.
    private val authExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "steam-auth-${authThreadSeq.incrementAndGet()}").apply { isDaemon = true }
    }

    // Single shared OkHttpClient across reconnects to avoid leaking Dispatchers and ConnectionPools.
    private val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            },
        )
        .connectionPool(ConnectionPool(24, 5, TimeUnit.MINUTES))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private var client: SteamClient? = null
    private var callbackManager: CallbackManager? = null
    private var sharedCdnClient: CdnClient? = null
    private var pumpThread: Thread? = null
    private var pumpFlag: AtomicBoolean? = null
    private val subscriptions = ArrayList<Closeable>()

    @Volatile private var connected = false

    @Volatile private var loggedIn = false

    @Volatile private var activeCellId = 0

    @Volatile private var activeSteamId64 = 0L

    @Volatile private var sessionReplacedExternally = false

    @Volatile private var expectedDisconnect = false

    private val lastLogonStartedAtMs = AtomicLong(0L)
    private val activeDownloads = AtomicInteger(0)

    private val connectFutureRef = AtomicReference<CompletableFuture<Unit>?>(null)
    private val logonFutureRef = AtomicReference<CompletableFuture<LoggedOnCallback>?>(null)
    private val licenseFutureRef = AtomicReference<CompletableFuture<List<License>>>(CompletableFuture())
    private val latestLicenses = AtomicReference<List<License>>(emptyList())

    fun beginDownloadActivity() {
        activeDownloads.incrementAndGet()
    }

    fun endDownloadActivity() {
        activeDownloads.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    fun hasActiveDownloads(): Boolean = activeDownloads.get() > 0

    fun currentLicenses(waitTimeoutMs: Long = 8_000L): List<License> {
        val cached = latestLicenses.get()
        if (cached.isNotEmpty()) return cached
        return try {
            licenseFutureRef.get().get(waitTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            latestLicenses.get()
        }
    }

    /**
     * Ensures a logged-in CM session using stored encrypted credentials.
     * Throws [SteamException] with [SteamErrorCode.AUTH_REQUIRED] when signed out or token expired/revoked.
     */
    fun ensureLoggedIn(timeoutMs: Long = 15_000L, forceReconnect: Boolean = false): ActiveSteamSession {
        val creds = vault.load()
            ?: throw SteamException(SteamErrorCode.AUTH_REQUIRED, "No stored Steam credentials", retryable = true)

        if (forceReconnect || sessionReplacedExternally) {
            sessionReplacedExternally = false
            teardownClient(expected = true)
        }

        synchronized(stateLock) {
            val c = client
            val cdn = sharedCdnClient
            if (connected && loggedIn && c != null && cdn != null) {
                return buildSessionSnapshot(c, cdn, creds)
            }
        }

        val c = ensureConnected(savedCellId = creds.cellId, timeoutMs = timeoutMs)
        val logonFuture = synchronized(stateLock) {
            if (loggedIn && sharedCdnClient != null) {
                return buildSessionSnapshot(c, sharedCdnClient!!, creds)
            }
            val existing = logonFutureRef.get()
            val now = System.currentTimeMillis()
            if (existing != null && !existing.isDone && now - lastLogonStartedAtMs.get() < LOGON_STALL_MS) {
                existing
            } else {
                val fresh = CompletableFuture<LoggedOnCallback>()
                logonFutureRef.set(fresh)
                licenseFutureRef.set(CompletableFuture())
                lastLogonStartedAtMs.set(now)
                val steamUser = c.getHandler(SteamUser::class.java)
                    ?: throw SteamException(SteamErrorCode.UNKNOWN, "SteamUser handler unavailable", retryable = true)
                val details = LogOnDetails(
                    username = creds.accountName,
                    accessToken = creds.refreshToken,
                    shouldRememberPassword = true,
                    cellID = creds.cellId.takeIf { it > 0 },
                    clientOSType = EOSType.AndroidUnknown,
                    machineName = safeDeviceName(deviceNamePrefix),
                )
                steamUser.logOn(details)
                fresh
            }
        }

        val result = try {
            logonFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            teardownClient(expected = true)
            throw SteamException(SteamErrorCode.NETWORK, "Steam logon timed out: ${e.message}", retryable = true, e)
        } catch (e: Exception) {
            throw SteamException(SteamErrorCode.NETWORK, "Steam logon failed: ${e.message}", retryable = true, e)
        }

        when (result.result) {
            EResult.OK -> {
                val cell = result.cellID
                if (cell > 0) {
                    activeCellId = cell
                    vault.updateCellId(cell)
                }
                val steamId = result.clientSteamID?.convertToUInt64() ?: creds.steamId64
                if (steamId > 0L) {
                    activeSteamId64 = steamId
                    if (creds.steamId64 != steamId) {
                        vault.save(creds.copy(steamId64 = steamId, cellId = if (cell > 0) cell else creds.cellId))
                    }
                }
                val (currentClient, cdn) = synchronized(stateLock) {
                    val cur = client
                    val curCdn = sharedCdnClient
                    if (cur === c && connected && loggedIn && curCdn != null) cur to curCdn else null to null
                }
                if (currentClient == null || cdn == null) {
                    throw SteamException(
                        SteamErrorCode.NETWORK,
                        "Steam session disconnected before logon completed",
                        retryable = true,
                    )
                }
                val latestCreds = vault.load() ?: creds
                return buildSessionSnapshot(currentClient, cdn, latestCreds)
            }

            EResult.Expired,
            EResult.Revoked,
            EResult.AccessDenied,
            EResult.InvalidPassword,
            EResult.InvalidLoginAuthCode,
            EResult.AccountLogonDenied,
            EResult.AccountLoginDeniedNeedTwoFactor,
            -> {
                vault.clear()
                teardownClient(expected = true)
                throw SteamException(
                    SteamErrorCode.AUTH_REQUIRED,
                    "Steam logon rejected: ${result.result}",
                    retryable = true,
                )
            }

            else -> {
                teardownClient(expected = true)
                throw SteamException(
                    SteamErrorCode.NETWORK,
                    "Steam logon EResult=${result.result}",
                    retryable = true,
                )
            }
        }
    }

    /** Connects to Steam CM anonymously (without logging in) for interactive QR / credentials auth. */
    fun ensureConnected(savedCellId: Int = 0, timeoutMs: Long = 12_000L): SteamClient {
        SteamCryptoInit.ensureInitialized()
        val future: CompletableFuture<Unit>
        val activeClient: SteamClient
        synchronized(stateLock) {
            val existing = client
            if (existing != null && connected) return existing
            val inflight = connectFutureRef.get()
            if (existing != null && inflight != null && !inflight.isDone) {
                activeClient = existing
                future = inflight
            } else {
                teardownClientLocked(expected = true)
                val created = createClientLocked(savedCellId)
                activeClient = created
                future = CompletableFuture()
                connectFutureRef.set(future)
                expectedDisconnect = false
                created.connect()
            }
        }

        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            teardownClient(expected = true)
            throw SteamException(SteamErrorCode.NETWORK, "CM connect failed: ${e.message}", retryable = true, e)
        }
        return activeClient
    }

    /**
     * Starts a Steam QR login session. Invokes [onChallengeUrl] immediately with the initial URL
     * and again whenever Steam rotates the QR challenge (~every 30s).
     */
    fun startQrAuth(onChallengeUrl: (String) -> Unit, onError: (Throwable) -> Unit): ActiveQrLogin {
        val cancelled = AtomicBoolean(false)
        val resultFuture = CompletableFuture<SteamCredentials>()
        val activeStepFuture = AtomicReference<CompletableFuture<*>?>(null)
        val submittedTask: Future<*> = authExecutor.submit {
            try {
                if (cancelled.get()) return@submit
                val c = ensureConnected(timeoutMs = 12_000L)
                if (cancelled.get()) return@submit
                val details = AuthSessionDetails().apply {
                    deviceFriendlyName = safeDeviceName(deviceNamePrefix)
                    platformType = EAuthTokenPlatformType.k_EAuthTokenPlatformType_SteamClient
                    clientOSType = EOSType.AndroidUnknown
                    persistentSession = true
                }
                val beginFuture = c.authentication.beginAuthSessionViaQR(details)
                activeStepFuture.set(beginFuture)
                if (cancelled.get()) {
                    beginFuture.cancel(true)
                    return@submit
                }
                val session: QrAuthSession = beginFuture.get(15, TimeUnit.SECONDS)
                if (cancelled.get()) return@submit
                session.challengeUrlChanged = IChallengeUrlChanged { updated ->
                    if (!cancelled.get()) {
                        updated?.challengeUrl?.let(onChallengeUrl)
                    }
                }
                session.challengeUrl?.let(onChallengeUrl)
                val pollFuture = session.pollingWaitForResult()
                activeStepFuture.set(pollFuture)
                if (cancelled.get()) {
                    pollFuture.cancel(true)
                    return@submit
                }
                val poll = pollFuture.get(QR_POLL_TIMEOUT_SEC, TimeUnit.SECONDS)
                if (cancelled.get()) return@submit
                val saved = finalizeInteractiveAuth(poll)
                resultFuture.complete(saved)
            } catch (e: Throwable) {
                val root = unwrapCause(e)
                if (!cancelled.get()) {
                    onError(root)
                    resultFuture.completeExceptionally(root)
                }
            } finally {
                activeStepFuture.set(null)
            }
        }
        return ActiveQrLogin(resultFuture) {
            cancelled.set(true)
            activeStepFuture.getAndSet(null)?.cancel(true)
            submittedTask.cancel(true)
            resultFuture.cancel(true)
        }
    }

    /** Starts a Steam account-name + password + Steam Guard login session. */
    fun startCredentialsAuth(
        username: String,
        password: String,
        authenticator: SteamGuardAuthenticator,
    ): CompletableFuture<SteamCredentials> {
        val future = CompletableFuture<SteamCredentials>()
        val activeStepFuture = AtomicReference<CompletableFuture<*>?>(null)
        val bridge = object : IAuthenticator {
            override fun acceptDeviceConfirmation(): CompletableFuture<Boolean> =
                authenticator.acceptDeviceConfirmation()

            override fun getDeviceCode(previousCodeWasIncorrect: Boolean): CompletableFuture<String> =
                authenticator.getDeviceCode(previousCodeWasIncorrect)

            override fun getEmailCode(email: String?, previousCodeWasIncorrect: Boolean): CompletableFuture<String> =
                authenticator.getEmailCode(email.orEmpty(), previousCodeWasIncorrect)
        }
        val submittedTask: Future<*> = authExecutor.submit {
            try {
                if (future.isCancelled) return@submit
                val c = ensureConnected(timeoutMs = 12_000L)
                if (future.isCancelled) return@submit
                val details = AuthSessionDetails().apply {
                    this.username = username
                    this.password = password
                    this.deviceFriendlyName = safeDeviceName(deviceNamePrefix)
                    this.platformType = EAuthTokenPlatformType.k_EAuthTokenPlatformType_SteamClient
                    this.clientOSType = EOSType.AndroidUnknown
                    this.persistentSession = true
                    this.authenticator = bridge
                }
                val beginFuture = c.authentication.beginAuthSessionViaCredentials(details)
                activeStepFuture.set(beginFuture)
                if (future.isCancelled) {
                    beginFuture.cancel(true)
                    return@submit
                }
                val session = beginFuture.get(15, TimeUnit.SECONDS)
                val pollFuture = session.pollingWaitForResult()
                activeStepFuture.set(pollFuture)
                if (future.isCancelled) {
                    pollFuture.cancel(true)
                    return@submit
                }
                val poll = pollFuture.get(CREDENTIALS_POLL_TIMEOUT_SEC, TimeUnit.SECONDS)
                if (future.isCancelled) return@submit
                val saved = finalizeInteractiveAuth(poll)
                future.complete(saved)
            } catch (e: Throwable) {
                future.completeExceptionally(unwrapCause(e))
            } finally {
                activeStepFuture.set(null)
            }
        }
        future.whenComplete { _, _ ->
            if (future.isCancelled) {
                activeStepFuture.getAndSet(null)?.cancel(true)
                submittedTask.cancel(true)
            }
        }
        return future
    }

    /** Revokes the stored refresh token on Steam CM (best-effort), disconnects, and wipes the vault. */
    fun signOut() {
        val creds = vault.load()
        if (creds != null) {
            runCatching {
                val tokenId = extractJwtTokenId(creds.refreshToken)
                val c = synchronized(stateLock) { client }
                if (tokenId != null && c != null && connected && loggedIn && creds.steamId64 > 0L) {
                    val unified = c.getHandler(SteamUnifiedMessages::class.java)
                    val authSvc = unified?.createService(Authentication::class.java)
                    if (authSvc != null) {
                        val req = CAuthentication_RefreshToken_Revoke_Request.newBuilder()
                            .setTokenId(tokenId)
                            .setSteamid(creds.steamId64)
                            .build()
                        val job = authSvc.revokeRefreshToken(req)
                        job.timeout = 5_000L
                        job.toFuture().get(5, TimeUnit.SECONDS)
                    }
                }
            }
        }
        vault.clear()
        sessionReplacedExternally = false
        latestLicenses.set(emptyList())
        teardownClient(expected = true)
    }

    fun shutdown() {
        teardownClient(expected = true)
        runCatching { sharedHttpClient.connectionPool.evictAll() }
    }

    /**
     * Proactively disconnects JavaSteam's CM session before launching an external Windows Steam
     * client (`dockhost` / `steamclient64.dll`) so the two sessions do not collide with
     * `LogonSessionReplaced`. Subsequent catalog/download calls will reconnect on demand.
     */
    fun disconnectForGameLaunch() {
        sessionReplacedExternally = false
        teardownClient(expected = true)
    }

    private fun finalizeInteractiveAuth(poll: AuthPollResult): SteamCredentials {
        val initial = SteamCredentials(
            accountName = poll.accountName,
            steamId64 = extractJwtSteamId(poll.refreshToken) ?: 0L,
            refreshToken = poll.refreshToken,
            guardData = poll.newGuardData,
            cellId = activeCellId,
        )
        vault.save(initial)
        val session = ensureLoggedIn(timeoutMs = 15_000L, forceReconnect = false)
        return session.credentials
    }

    private fun createClientLocked(savedCellId: Int): SteamClient {
        cmCacheFile.parentFile?.mkdirs()
        val config = SteamConfiguration.create { builder ->
            builder.withHttpClient(sharedHttpClient)
            builder.withProtocolTypes(EnumSet.of(ProtocolTypes.WEB_SOCKET, ProtocolTypes.TCP))
            builder.withDirectoryFetch(true)
            builder.withServerListProvider(FileServerListProvider(cmCacheFile))
            if (savedCellId > 0) {
                builder.withCellID(savedCellId)
            }
        }
        val c = SteamClient(config)
        val mgr = CallbackManager(c)
        val cdn = CdnClient(c)
        client = c
        callbackManager = mgr
        sharedCdnClient = cdn
        subscriptions.clear()

        subscriptions += mgr.subscribe(ConnectedCallback::class.java) { _ ->
            val future = synchronized(stateLock) {
                if (client !== c) return@subscribe
                connected = true
                connectFutureRef.get()
            }
            future?.complete(Unit)
        }

        subscriptions += mgr.subscribe(DisconnectedCallback::class.java) { cb ->
            val (wasExpected, cf, lf) = synchronized(stateLock) {
                if (client !== c) return@subscribe
                val exp = expectedDisconnect || cb.isUserInitiated
                connected = false
                loggedIn = false
                Triple(exp, connectFutureRef.get(), logonFutureRef.get())
            }
            val err = IllegalStateException("Disconnected from Steam CM (userInitiated=${cb.isUserInitiated})")
            cf?.completeExceptionally(err)
            lf?.completeExceptionally(err)
            if (!wasExpected) {
                Log.w(TAG, "Unexpected CM disconnect")
            }
        }

        subscriptions += mgr.subscribe(LoggedOnCallback::class.java) { cb ->
            val lf = synchronized(stateLock) {
                if (client !== c) return@subscribe
                if (cb.result == EResult.OK) {
                    loggedIn = true
                    sessionReplacedExternally = false
                } else {
                    loggedIn = false
                }
                logonFutureRef.get()
            }
            lf?.complete(cb)
        }

        subscriptions += mgr.subscribe(LoggedOffCallback::class.java) { cb ->
            synchronized(stateLock) {
                if (client !== c) return@subscribe
                loggedIn = false
            }
            val elapsedSinceLogon = System.currentTimeMillis() - lastLogonStartedAtMs.get()
            if (cb.result == EResult.LogonSessionReplaced || cb.result == EResult.LoggedInElsewhere) {
                if (elapsedSinceLogon > SELF_EVICTION_GRACE_MS) {
                    sessionReplacedExternally = true
                    Log.w(TAG, "Steam session replaced by another client (${cb.result}); skipping auto-reconnect")
                }
            } else {
                Log.w(TAG, "Steam LoggedOff: ${cb.result}")
            }
        }

        subscriptions += mgr.subscribe(LicenseListCallback::class.java) { cb ->
            if (cb.result == EResult.OK) {
                val copy = ArrayList(cb.licenseList)
                latestLicenses.set(copy)
                licenseFutureRef.get().complete(copy)
            }
        }

        val myPumpRunning = AtomicBoolean(true)
        pumpFlag = myPumpRunning
        pumpThread = Thread({
            while (myPumpRunning.get()) {
                try {
                    mgr.runWaitAllCallbacks(500L)
                } catch (_: InterruptedException) {
                    break
                } catch (e: Throwable) {
                    Log.w(TAG, "CallbackManager pump error: ${e.message}")
                }
            }
        }, "steam-cm-pump").apply {
            isDaemon = true
            start()
        }

        return c
    }

    private fun teardownClient(expected: Boolean) = synchronized(stateLock) {
        teardownClientLocked(expected)
    }

    private fun teardownClientLocked(expected: Boolean) {
        expectedDisconnect = expected
        pumpFlag?.set(false)
        pumpFlag = null
        subscriptions.forEach { runCatching { it.close() } }
        subscriptions.clear()
        val oldClient = client
        client = null
        callbackManager = null
        // Intentionally drop reference without closing sharedCdnClient's underlying sharedHttpClient
        // while in-flight requests may still be unwinding.
        sharedCdnClient = null
        connected = false
        loggedIn = false
        pumpThread?.interrupt()
        pumpThread = null
        runCatching { oldClient?.disconnect() }
        connectFutureRef.getAndSet(null)?.cancel(false)
        logonFutureRef.getAndSet(null)?.cancel(false)
    }

    private fun buildSessionSnapshot(c: SteamClient, cdn: CdnClient, creds: SteamCredentials): ActiveSteamSession {
        val steamApps = c.getHandler(SteamApps::class.java)
            ?: throw SteamException(SteamErrorCode.UNKNOWN, "SteamApps handler unavailable", retryable = true)
        val steamContent = c.getHandler(SteamContent::class.java)
            ?: throw SteamException(SteamErrorCode.UNKNOWN, "SteamContent handler unavailable", retryable = true)
        val unified = c.getHandler(SteamUnifiedMessages::class.java)
            ?: throw SteamException(
                SteamErrorCode.UNKNOWN,
                "SteamUnifiedMessages handler unavailable",
                retryable = true,
            )
        val player = unified.createService(Player::class.java)
        val cloud = unified.createService(Cloud::class.java)
        return ActiveSteamSession(
            client = c,
            steamApps = steamApps,
            steamContent = steamContent,
            playerService = player,
            cloudService = cloud,
            httpClient = sharedHttpClient,
            cdnClient = cdn,
            credentials = creds,
            cellId = activeCellId.takeIf { it > 0 } ?: creds.cellId,
        )
    }

    class ActiveQrLogin(val result: CompletableFuture<SteamCredentials>, private val onCancel: () -> Unit) {
        fun cancel() = onCancel()
    }

    companion object {
        private const val TAG = "SteamSession"
        private const val LOGON_STALL_MS = 12_000L
        private const val SELF_EVICTION_GRACE_MS = 15_000L
        private const val QR_POLL_TIMEOUT_SEC = 180L
        private const val CREDENTIALS_POLL_TIMEOUT_SEC = 180L

        fun safeDeviceName(prefix: String): String {
            val model = runCatching { Build.MODEL }.getOrNull()?.trim().orEmpty()
            return if (model.isNotEmpty()) "$prefix ($model)" else "$prefix Android"
        }

        fun unwrapCause(t: Throwable): Throwable {
            var cur = t
            while (cur.cause != null &&
                (cur is java.util.concurrent.ExecutionException || cur is java.util.concurrent.CompletionException)
            ) {
                cur = cur.cause!!
            }
            return cur
        }

        internal fun extractJwtPayload(jwt: String): JSONObject? {
            val parts = jwt.split('.')
            if (parts.size < 2) return null
            return try {
                val decoded = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                JSONObject(String(decoded, Charsets.UTF_8))
            } catch (_: Exception) {
                try {
                    val decoded = java.util.Base64.getUrlDecoder().decode(parts[1])
                    JSONObject(String(decoded, Charsets.UTF_8))
                } catch (_: Exception) {
                    null
                }
            }
        }

        fun extractJwtSteamId(jwt: String): Long? = extractJwtPayload(jwt)?.optString("sub", "")?.toLongOrNull()

        fun extractJwtTokenId(jwt: String): Long? = extractJwtPayload(jwt)?.optString("jti", "")?.toLongOrNull()

        fun isRateLimited(t: Throwable): Boolean = (t as? AuthenticationException)?.result == EResult.RateLimitExceeded

        fun isExpired(t: Throwable): Boolean = (t as? AuthenticationException)?.result == EResult.Expired
    }
}
