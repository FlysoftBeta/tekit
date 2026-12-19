package app.tekit

import android.content.Context
import android.os.SystemClock
import app.tekit.vpn.VpnController

internal const val VPN_RETRY_MS = 5_000L

internal class VpnStartBackoff {
    private var failureBackoffMs = 0L
    private var nextStartAttemptAt = 0L

    fun waiting(): Boolean = SystemClock.elapsedRealtime() < nextStartAttemptAt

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
        nextStartAttemptAt = SystemClock.elapsedRealtime() + failureBackoffMs
    }

    fun reset() {
        failureBackoffMs = 0L
        nextStartAttemptAt = 0L
    }
}

internal fun applyDisabledVpnPolicy(context: Context, policy: ProfileVpnPolicy, live: Boolean) {
    try {
        policy.disable()
    } finally {
        if (live) VpnController.stop(context)
    }
}
