package com.mrtt.client

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class MaxCallRetryTest {
    @Test
    fun retriesOnlyTransientIoFailuresWithBoundedAttempts() = runBlocking {
        var calls = 0
        val value = retryTransientMaxCall(delayForAttempt = { 0L }) {
            calls++
            if (calls < 3) throw IOException("temporary")
            "ready"
        }
        assertEquals("ready", value)
        assertEquals(3, calls)
    }

    @Test
    fun doesNotRetryApplicationOrAuthenticationErrors() = runBlocking {
        var calls = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                retryTransientMaxCall(delayForAttempt = { 0L }) {
                    calls++
                    error("invalid MAX token")
                }
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun retryDelayIsIncreasingAndCapped() {
        assertEquals(300L, maxCallRetryDelayMillis(1))
        assertEquals(700L, maxCallRetryDelayMillis(2))
        assertEquals(1_200L, maxCallRetryDelayMillis(3))
        assertEquals(1_200L, maxCallRetryDelayMillis(100))
    }
}
