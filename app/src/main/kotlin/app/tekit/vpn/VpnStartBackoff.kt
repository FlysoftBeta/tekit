package app.tekit.vpn

import android.content.Context
import android.os.SystemClock

internal const val VPN_RETRY_MS = 5_000L

internal class VpnStartBackoff(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var failureBackoffMs = 0L
    private var nextStartAttemptAt = 0L

    fun waiting(): Boolean = now() < nextStartAttemptAt

    /** Clears the retry delay when a prerequisite for startup becomes unavailable. */
    fun canAttempt(available: Boolean): Boolean {
        if (!available) reset()
        return available && !waiting()
    }

    /**
     * Arms the delay before the next start attempt. It is armed on every attempt, so a service that
     * keeps failing or refuses to start is retried with growing backoff instead of every tick.
     */
    fun arm() {
        failureBackoffMs =
            if (failureBackoffMs <= 0L) {
                VPN_RETRY_MS
            } else {
                (failureBackoffMs * 2).coerceAtMost(60_000L)
            }
        nextStartAttemptAt = now() + failureBackoffMs
    }

    fun reset() {
        failureBackoffMs = 0L
        nextStartAttemptAt = 0L
    }
}

internal fun applyDisabledVpnPolicy(
    context: Context,
    policy: ProfileVpnPolicy,
    live: Boolean,
    stillCurrent: () -> Boolean = { true },
) {
    try {
        policy.disable(stillCurrent)
    } finally {
        if (live && stillCurrent()) VpnController.stop(context)
    }
}
