package io.github.depotcore.steam

import java.util.concurrent.CompletableFuture

/** Normalized error classification returned by `:steam-sdk` APIs. */
enum class SteamErrorCode {
    AUTH_REQUIRED,
    ACCESS_DENIED,
    NOT_FOUND,
    UNSUPPORTED,
    NETWORK,
    STORAGE_FULL,
    CORRUPT,
    IO,
    UNKNOWN,
}

/** Checked-free SDK exception carrying a machine-readable [SteamErrorCode] and retry hint. */
class SteamException(
    val code: SteamErrorCode,
    override val message: String,
    val retryable: Boolean = false,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Interactive Steam Guard challenge callback for password-based logins.
 * Decouples callers from JavaSteam's internal `IAuthenticator` type.
 */
interface SteamGuardAuthenticator {
    /** Return true if the caller supports approving the login on the Steam Mobile App. */
    fun acceptDeviceConfirmation(): CompletableFuture<Boolean>

    /** Prompt the user for a 5-character Steam Guard Mobile Authenticator (TOTP) code. */
    fun getDeviceCode(previousCodeWasIncorrect: Boolean): CompletableFuture<String>

    /** Prompt the user for a Steam Guard email verification code sent to [emailDomain]. */
    fun getEmailCode(emailDomain: String, previousCodeWasIncorrect: Boolean): CompletableFuture<String>
}
