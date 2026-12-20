package app.tekit.companion

import android.content.Context
import android.util.Log
import app.tekit.UnlockState
import app.tekit.protocol.describe
import app.tekit.sharing.livePrimaryPreferences
import app.tekit.sharing.primaryPreferenceSync
import app.tekit.vpn.ForwarderAction
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VPN_RETRY_MS
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnStartBackoff
import app.tekit.vpn.VpnStartupPolicy
import app.tekit.vpn.applyDisabledVpnPolicy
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

/** Reconciles Main User VPN policy with the intent confirmed by the Primary. */
internal object CompanionVpnStartup {
    private const val TAG = "CompanionVpnStartup"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backoff = VpnStartBackoff()
    private val forwarderLock = Mutex()

    fun start(context: Context) {
        UnlockState.runWhenUnlocked(context.applicationContext) { unlocked ->
            scope.launch { watchForwarder(unlocked) }
        }
    }

    private suspend fun watchForwarder(context: Context) {
        val policy = ProfileVpnPolicy(context)
        livePrimaryPreferences.map { it?.vpnWanted }.distinctUntilChanged().collectLatest { wanted ->
            if (wanted == null) {
                stopDisconnectedForwarder(context)
                return@collectLatest
            }
            forwarderLock.withLock { backoff.reset() }
            while (true) {
                reconcileSafely {
                    forwarderLock.withLock { reconcileForwarder(context, policy, wanted) }
                }
                delay(VPN_RETRY_MS)
            }
        }
    }

    private suspend fun stopDisconnectedForwarder(context: Context) {
        // A pending start request may reach the service after the connection closes.
        VpnController.state.first(VpnStartupPolicy::isLive)
        reconcileSafely {
            forwarderLock.withLock {
                if (livePrimaryPreferences.value == null && VpnStartupPolicy.isLive(VpnController.state.value)) {
                    VpnController.stop(context)
                }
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

    /** Retries the same Companion policy and service operation from the foreground UI. */
    suspend fun retryForwarder(context: Context) {
        forwarderLock.withLock {
            if (livePrimaryPreferences.value?.vpnWanted != true) return
            backoff.reset()
            reconcileForwarder(context, ProfileVpnPolicy(context), wanted = true)
        }
    }

    private fun reconcileForwarder(context: Context, policy: ProfileVpnPolicy, wanted: Boolean) {
        val connection = primaryPreferenceSync.liveConnection() ?: return
        val stillCurrent = { connection.matchesVpnIntent(wanted) }
        if (!stillCurrent()) return
        val state = VpnController.state.value
        val ready = wanted && policy.readiness() == ProfileVpnReadiness.READY
        if (!stillCurrent()) return
        val action = VpnStartupPolicy.followForwarder(wanted, ready, state)
        if (!wanted) {
            applyDisabledVpnPolicy(context, policy, action == ForwarderAction.STOP, stillCurrent)
            backoff.reset()
            return
        }
        if (action == ForwarderAction.STOP) {
            backoff.reset()
            VpnController.stop(context)
            return
        }
        val enabled = ready || policy.enable(stillCurrent) == ProfileVpnReadiness.READY
        val afterPolicy = VpnController.state.value
        if (VpnStartupPolicy.isLive(afterPolicy)) {
            backoff.reset()
        } else if (VpnStartupPolicy.followForwarder(wanted, enabled, afterPolicy) == ForwarderAction.START &&
            !backoff.waiting() && stillCurrent()
        ) {
            backoff.arm()
            VpnController.start(context)
        }
    }
}
