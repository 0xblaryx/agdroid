package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Exact reconnect schedule matching iOS `RemoteRetryBackoff` (`RemoteReconnect.swift:4-16`). */
class BackoffTest {
    private val expectedMs = listOf(
        1_000L,
        2_000L,
        4_000L,
        8_000L,
        16_000L,
        30_000L,
        30_000L,
        30_000L,
        256_000L,
        300_000L,
        300_000L,
    )

    @Test fun delayMatchesIosScheduleExactly() {
        val actual = (1..expectedMs.size).map(Backoff::delayMs)
        assertEquals(expectedMs, actual)
        // Edge and large failure counts stay bounded without overflow.
        assertEquals(1_000L, Backoff.delayMs(0))
        assertEquals(1_000L, Backoff.delayMs(-5))
        assertEquals(300_000L, Backoff.delayMs(100))
        assertEquals(300_000L, Backoff.delayMs(Int.MAX_VALUE))
    }

    @Test fun statefulBackoffAdvancesAndResets() {
        val backoff = Backoff()
        assertEquals(0, backoff.failures)
        val observed = List(expectedMs.size) { backoff.nextDelayMs() }
        assertEquals(expectedMs, observed)
        assertEquals(expectedMs.size, backoff.failures)

        backoff.reset()
        assertEquals(0, backoff.failures)
        assertEquals(1_000L, backoff.nextDelayMs())
        assertEquals(2_000L, backoff.nextDelayMs())
        assertEquals(2, backoff.failures)
    }
}
