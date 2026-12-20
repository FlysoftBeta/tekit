package app.tekit.companion

import android.content.Context
import android.util.Log
import app.tekit.UnlockState
import app.tekit.protocol.describe
import app.tekit.sharing.livePrimaryPreferences
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.CrossProfileVpnState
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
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
        combine(livePrimaryPreferences, CrossProfileVpnSession.state) { preferences, session ->
            val wanted = preferences?.vpnWanted
            wanted to (wanted == true && session == CrossProfileVpnState.Connected)
        }.distinctUntilChanged().collectLatest { (wanted, _) ->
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
            if (!confirmedCompanionIntent(true)) return
            backoff.reset()
            reconcileForwarder(context, ProfileVpnPolicy(context), wanted = true)
        }
    }

    private fun reconcileForwarder(context: Context, policy: ProfileVpnPolicy, wanted: Boolean) {
        if (!confirmedCompanionIntent(wanted)) return
        val state = VpnController.state.value
        if (!wanted) {
            applyDisabledVpnPolicy(context, policy, VpnStartupPolicy.isLive(state))
            backoff.reset()
            return
        }
        val readiness = policy.readiness()
        if (!confirmedCompanionIntent(true)) return
        if (readiness != ProfileVpnReadiness.READY && VpnStartupPolicy.isLive(state)) {
            backoff.reset()
            VpnController.stop(context)
            return
        }
        val ready = readiness == ProfileVpnReadiness.READY || policy.enable() == ProfileVpnReadiness.READY
        val afterPolicy = VpnController.state.value
        val action = VpnStartupPolicy.followForwarder(
            wanted = true,
            androidAllowsVpn = ready,
            sessionConnected = CrossProfileVpnSession.state.value == CrossProfileVpnState.Connected,
            state = afterPolicy,
        )
        if (VpnStartupPolicy.isLive(afterPolicy)) {
            backoff.reset()
        } else if (action == ForwarderAction.START &&
            !backoff.waiting() && confirmedCompanionIntent(true)
        ) {
            backoff.arm()
            VpnController.start(context)
        }
    }

    private fun confirmedCompanionIntent(wanted: Boolean): Boolean =
        livePrimaryPreferences.value?.vpnWanted == wanted
}
