package app.tekit.companion

import android.content.Context
import android.util.Log
import app.tekit.UnlockState
import app.tekit.permissions.VpnPolicyRecovery
import app.tekit.protocol.describe
import app.tekit.sharing.PrimaryPreferenceSync
import app.tekit.vpn.ForwarderAction
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VPN_RETRY_MS
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnStartBackoff
import app.tekit.vpn.VpnStartupPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Reconciles Main User forwarding with Primary's live intent and Android's local policy. */
internal class CompanionVpnStartup(
    private val preferenceSync: PrimaryPreferenceSync,
    private val recovery: VpnPolicyRecovery,
) {
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val reconcileLock = Mutex()
    private val backoff = VpnStartBackoff()

    val state get() = VpnController.state

    /** Recovery for a connected Companion follows the live Primary intent. */
    fun canRecover(): Boolean =
        preferenceSync.liveConnection()?.canApplyVpnIntent(wanted = true) == true

    fun start(context: Context) {
        UnlockState.runWhenUnlocked(context.applicationContext) { unlocked ->
            scope.launch { watchForwarder(unlocked) }
        }
    }

    private suspend fun watchForwarder(context: Context) {
        preferenceSync.preferences.map { it?.vpnWanted }.distinctUntilChanged().collectLatest { wanted ->
            if (wanted == null) {
                stopDisconnectedForwarder(context)
                return@collectLatest
            }
            backoff.reset()
            while (true) {
                reconcileSafely { reconcileLock.withLock { reconcileForwarder(context, wanted) } }
                delay(VPN_RETRY_MS)
            }
        }
    }

    private suspend fun stopDisconnectedForwarder(context: Context) {
        // A pending start request may reach the service after the connection closes.
        VpnController.state.first(VpnStartupPolicy::isLive)
        reconcileSafely {
            if (preferenceSync.preferences.value == null && VpnStartupPolicy.isLive(VpnController.state.value)) {
                VpnController.stop(context)
            }
        }
    }

    private suspend fun reconcileSafely(action: suspend () -> Unit) {
        try {
            action()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.w(TAG, "could not reconcile the main-user VPN: ${failure.describe()}", failure)
        }
    }

    /** Retries forwarding from the foreground UI. */
    suspend fun retryForwarder(context: Context) = withContext(worker) {
        reconcileLock.withLock {
            backoff.reset()
            reconcileForwarder(context, wanted = true)
        }
    }

    private suspend fun reconcileForwarder(context: Context, wanted: Boolean) {
        val connection = preferenceSync.liveConnection() ?: return
        val stillCurrent = { connection.canApplyVpnIntent(wanted) }
        if (!stillCurrent()) return
        val readiness = recovery.reconcile(wanted, stillCurrent) { current ->
            if (current != ProfileVpnReadiness.READY && VpnStartupPolicy.isLive(VpnController.state.value) &&
                stillCurrent()
            ) {
                VpnController.stop(context)
            }
        }
        val ready = readiness == ProfileVpnReadiness.READY
        if (VpnStartupPolicy.followForwarder(wanted, ready, VpnController.state.value) != ForwarderAction.START) {
            backoff.reset()
            return
        }
        if (backoff.canAttempt(connection.endpoint.isReady()) && stillCurrent()) {
            backoff.arm()
            VpnController.start(context)
        }
    }
}

private const val TAG = "CompanionVpnStartup"
