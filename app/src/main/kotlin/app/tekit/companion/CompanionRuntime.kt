package app.tekit.companion

import android.os.SystemClock
import android.util.Log
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.delay

/** The Companion's daemon entry point for opening the fixed Primary dock. */
internal class CompanionRuntime {
    private val daemonClient = DaemonClient()

    suspend fun openPrimaryDock() {
        val startedAt = SystemClock.elapsedRealtime()
        do {
            if (DaemonRegistry.isConnected()) {
                try {
                    daemonClient.call(Methods.DockOpen, Unit)
                    return
                } catch (failure: RpcException) {
                    if (!DockCompanionWait.isRetryable(failure.code)) {
                        Log.w(TAG, "could not open the managed dock: ${failure.describe()}", failure)
                        return
                    }
                }
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            if (!DockCompanionWait.hasTimeLeft(elapsedMs, DaemonRegistry.isAttaching())) break
            delay(DockCompanionWait.POLL_INTERVAL_MS)
        } while (true)
        Log.w(TAG, "the Companion session did not become available before the dock wait ended")
    }

    private companion object {
        const val TAG = "CompanionRuntime"
    }
}

/**
 * The bounded wait of the Companion trampoline for the daemon and its companion session.
 *
 * The daemon's companion session becomes visible only after its bridge attaches, so a connected
 * registry can still answer `dock.open` with an attach-race failure for a moment. The trampoline
 * retries those failures and keeps waiting for a daemon while [hasTimeLeft] holds; a daemon that is
 * still hashing the APK during its attach gets a longer, still bounded, window.
 */
internal object DockCompanionWait {
    const val TIMEOUT_MS = 5_000L
    const val ATTACHING_TIMEOUT_MS = 60_000L
    const val POLL_INTERVAL_MS = 100L

    fun timeoutMs(attaching: Boolean): Long = if (attaching) ATTACHING_TIMEOUT_MS else TIMEOUT_MS

    fun hasTimeLeft(elapsedMs: Long, attaching: Boolean): Boolean =
        elapsedMs < timeoutMs(attaching)

    /** Whether a failed `dock.open` can be retried while the companion session attaches. */
    fun isRetryable(code: ErrorCode): Boolean =
        code == ErrorCode.UNAVAILABLE ||
            code == ErrorCode.DISCONNECTED ||
            code == ErrorCode.PERMISSION_DENIED
}
