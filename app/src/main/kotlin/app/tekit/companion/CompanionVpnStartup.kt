package app.tekit.companion

import android.content.Context
import android.util.Log
import app.tekit.UnlockState
import app.tekit.protocol.describe
import app.tekit.sharing.PrimaryPreferenceSync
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
import kotlinx.coroutines.withContext

/** Reconciles Main User VPN policy with the intent confirmed by the Primary. */
internal class CompanionVpnStartup(private val preferenceSync: PrimaryPreferenceSync) {
    // Watcher ticks and foreground retries serialize their policy operations here.
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val backoff = VpnStartBackoff()

    val state get() = VpnController.state

    /** The live grant check includes Main User management authority. */
    fun canRecover(): Boolean =
        preferenceSync.liveConnection()?.canApplyVpnIntent(wanted = true) == true

    fun start(context: Context) {
        UnlockState.runWhenUnlocked(context.applicationContext) { unlocked ->
            scope.launch { watchForwarder(unlocked) }
        }
    }

    private suspend fun watchForwarder(context: Context) {
        val policy = ProfileVpnPolicy(context)
        preferenceSync.preferences.map { it?.vpnWanted }.distinctUntilChanged().collectLatest { wanted ->
            if (wanted == null) {
                stopDisconnectedForwarder(context)
                return@collectLatest
            }
            backoff.reset()
            while (true) {
                reconcileSafely { reconcileForwarder(context, policy, wanted) }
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

    private fun reconcileSafely(action: () -> Unit) {
        try {
            action()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.w(TAG, "could not reconcile the main-user VPN: ${failure.describe()}", failure)
        }
    }

    /** Retries the same Companion policy and service operation from the foreground UI. */
    suspend fun retryForwarder(context: Context) = withContext(worker) {
        if (preferenceSync.preferences.value?.vpnWanted != true) return@withContext
        backoff.reset()
        reconcileForwarder(context, ProfileVpnPolicy(context), wanted = true)
    }

    private fun reconcileForwarder(context: Context, policy: ProfileVpnPolicy, wanted: Boolean) {
        val connection = preferenceSync.liveConnection() ?: return
        if (!connection.matchesVpnIntent(wanted)) return
        val stillCurrent = { connection.canApplyVpnIntent(wanted) }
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
            return
        }
        if (!stillCurrent()) return
        if (backoff.canAttempt(connection.endpoint.isReady()) &&
            VpnStartupPolicy.followForwarder(wanted, enabled, afterPolicy) == ForwarderAction.START
        ) {
            backoff.arm()
            VpnController.start(context)
        }
    }
}

private const val TAG = "CompanionVpnStartup"
