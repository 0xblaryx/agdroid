package dev.agdroid.core

/**
 * Shared reconnect backoff (iOS `RemoteRetryBackoff`, `agtermCore/Sources/agtermCore/RemoteReconnect.swift:4-16`):
 * 1, 2, 4, 8, 16, 30, 30, 30, 256, 300, 300… seconds.
 * A sleeping host should not be retried every 30 s all night, nor given up on.
 */
class Backoff(private val delayForFailure: (Int) -> Long = ::delayMs) {
    var failures: Int = 0
        private set

    fun nextDelayMs(): Long {
        failures++
        return delayForFailure(failures)
    }

    fun reset() {
        failures = 0
    }

    companion object {
        const val FIRST_CAP_MS = 30_000L
        const val LATE_CAP_MS = 300_000L
        /** Consecutive failures before the cap grows from 30 s to 300 s. */
        const val FAILURES_BEFORE_LATE_CAP = 8

        /** Wait after the [failures]-th consecutive failure, counted from 1. */
        fun delayMs(failures: Int): Long {
            val n = failures.coerceAtLeast(1)
            val cap = if (n > FAILURES_BEFORE_LATE_CAP) LATE_CAP_MS else FIRST_CAP_MS
            val shift = (n - 1).coerceAtMost(30)
            return minOf(1_000L shl shift, cap)
        }
    }
}
