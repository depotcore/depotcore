package io.github.depotcore.core

import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

/** Normalized error classification returned by `depotcore` APIs. */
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

/** Unwraps [ExecutionException] / [CompletionException] chains to the underlying cause. */
fun unwrapDepotCause(error: Throwable): Throwable {
    var cur = error
    while ((cur is ExecutionException || cur is CompletionException) && cur.cause != null) {
        cur = cur.cause!!
    }
    return cur
}
