package com.mrtt.client

import kotlinx.coroutines.delay
import java.io.IOException

/** Bounded retry for transient MAX network/server failures only. API/auth errors
 * are intentionally not retried, so invalid credentials do not add latency. */
internal suspend fun <T> retryTransientMaxCall(
    attempts: Int = 3,
    delayForAttempt: (Int) -> Long = ::maxCallRetryDelayMillis,
    block: () -> T,
): T {
    require(attempts > 0) { "attempts must be positive" }
    var lastError: IOException? = null
    for (attempt in 1..attempts) {
        try {
            return block()
        } catch (error: IOException) {
            lastError = error
            if (attempt < attempts) {
                delay(delayForAttempt(attempt).coerceIn(0L, MAX_RETRY_DELAY_MS))
            }
        }
    }
    throw checkNotNull(lastError)
}

internal fun maxCallRetryDelayMillis(attempt: Int): Long =
    when (attempt.coerceAtLeast(1)) {
        1 -> 300L
        2 -> 700L
        else -> 1_200L
    }

private const val MAX_RETRY_DELAY_MS = 5_000L
