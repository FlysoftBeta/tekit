package app.tekit.companion

import android.content.Context
import android.util.Log
import app.tekit.vpn.ForwarderAction
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.UnlockState
import app.tekit.vpn.VPN_RETRY_MS
import app.tekit.vpn.VpnStartBackoff
import app.tekit.vpn.VpnStartupPolicy
import app.tekit.vpn.applyDisabledVpnPolicy
import app.tekit.protocol.describe
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.CrossProfileVpnState
import app.tekit.vpn.VpnController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Reconciles Main User VPN policy with the intent confirmed by the Primary. */
internal object CompanionVpnStartup {
    private const val TAG = "CompanionVpnStartup"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vpnChanges = Channel<Unit>(Channel.CONFLATED)
    private val backoff = VpnStartBackoff()
    private val forwarderLock = Mutex()

    fun start(context: Context) {
        UnlockState.runWhenUnlocked(context.applicationContext) { unlocked ->
            scope.launch {
                combine(CrossProfileVpnSession.state, CrossProfileVpnSession.vpnWanted) { _, _ -> Unit }
                    .collect { vpnChanges.trySend(Unit) }
            }
            scope.launch { watchForwarder(unlocked) }
        }
    }

    private suspend fun watchForwarder(context: Context) {
        val policy = ProfileVpnPolicy(context)
        while (true) {
            try {
                forwarderLock.withLock { reconcileForwarder(context, policy) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not reconcile the main-user VPN: ${failure.describe()}", failure)
            }
            if (withTimeoutOrNull(VPN_RETRY_MS) { vpnChanges.receive() } != null) {
                forwarderLock.withLock { backoff.reset() }
            }
        }
    }

    /** Retries the same Companion policy and service operation from the foreground UI. */
    suspend fun retryForwarder(context: Context) {
        forwarderLock.withLock {
            backoff.reset()
            reconcileForwarder(context, ProfileVpnPolicy(context))
        }
    }

    private fun reconcileForwarder(context: Context, policy: ProfileVpnPolicy) {
        val paired = CrossProfileVpnSession.state.value == CrossProfileVpnState.Connected
        val wanted = CrossProfileVpnSession.vpnWanted.value.takeIf { paired }
        val state = VpnController.state.value
        val readiness = if (wanted == true) policy.readiness() else null
        val action = VpnStartupPolicy.followForwarder(
            wanted = wanted,
            androidAllowsVpn = readiness == ProfileVpnReadiness.READY,
            sessionConnected = paired,
            state = state,
        )
        if (wanted == false) {
            if (confirmedCompanionIntent(false)) {
                applyDisabledVpnPolicy(context, policy, action == ForwarderAction.STOP)
                backoff.reset()
            }
            return
        }
        if (action == ForwarderAction.STOP) {
            backoff.reset()
            VpnController.stop(context)
            return
        }
        if (wanted != true || !confirmedCompanionIntent(true)) return
        val ready = readiness == ProfileVpnReadiness.READY || policy.enable() == ProfileVpnReadiness.READY
        val afterPolicy = VpnStartupPolicy.followForwarder(true, ready, true, VpnController.state.value)
        if (VpnStartupPolicy.isLive(VpnController.state.value)) {
            backoff.reset()
        } else if (afterPolicy == ForwarderAction.START &&
            !backoff.waiting() && confirmedCompanionIntent(true)
        ) {
            backoff.arm()
            VpnController.start(context)
        }
    }

    private fun confirmedCompanionIntent(wanted: Boolean): Boolean =
        CrossProfileVpnSession.state.value == CrossProfileVpnState.Connected &&
            CrossProfileVpnSession.vpnWanted.value == wanted
}
