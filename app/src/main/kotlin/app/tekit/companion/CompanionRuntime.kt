package app.tekit.companion

import android.app.Application
import android.os.SystemClock
import android.util.Log
import app.tekit.MainProcessRuntime
import app.tekit.ManagedProfilePointer
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.companion.activation.ActivationController
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.sharing.CompanionProfileBridge
import app.tekit.sharing.primaryPreferenceSync
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.VpnProcessMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Starts Companion services and opens the fixed Primary Dock through the daemon. */
internal class CompanionRuntime(
    private val application: Application,
    private val authority: ManagementAuthority,
) : MainProcessRuntime {
    override val role: RuntimeRole get() = RuntimeRole.COMPANION

    private val daemonClient = DaemonClient()

    override fun start() {
        ActivationController.start(application)
        CrossProfileVpnSession.install(
            application,
            VpnProcessMode.FORWARDER,
            managedProfileUser = { ManagedProfilePointer.read(application) },
            hasLocalAuthority = authority::companionAllowed,
            bridge = CompanionProfileBridge(application),
        )
        CompanionVpnStartup.start(application)
    }

    suspend fun openPrimaryDock() {
        val connection = primaryPreferenceSync.liveConnection() ?: return
        val startedAt = SystemClock.elapsedRealtime()
        do {
            if (!connection.isLive()) return
            if (DaemonRegistry.isConnected()) {
                try {
                    dispatchDockIfPrimaryLive(
                        readPreferences = { withContext(Dispatchers.IO) { connection.readPreferences() } },
                        primaryIsLive = connection::isLive,
                    ) {
                        daemonClient.call(Methods.DockOpen, Unit)
                    }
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

/** Rechecks the gesture's Primary connection on return from the worker's fresh read. */
internal suspend fun dispatchDockIfPrimaryLive(
    readPreferences: suspend () -> SharedPrimaryPreferences?,
    primaryIsLive: () -> Boolean,
    dispatch: suspend () -> Unit,
) {
    if (readPreferences() != null && primaryIsLive()) dispatch()
}

/**
 * The bounded wait of the Companion trampoline for the daemon and its companion session while
 * the Primary connection is active.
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
