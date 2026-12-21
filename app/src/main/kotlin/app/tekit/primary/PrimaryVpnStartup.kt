package app.tekit.primary

import android.content.Context
import android.util.Log
import app.tekit.UnlockState
import app.tekit.mihomo.MihomoCore
import app.tekit.permissions.VpnPolicyRecovery
import app.tekit.protocol.describe
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VPN_RETRY_MS
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnStartBackoff
import app.tekit.vpn.VpnStartupPolicy
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Reconciles the Primary's persisted VPN intent and local VPN policy. */
internal object PrimaryVpnStartup {
    private const val TAG = "PrimaryVpnStartup"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vpnChanges = Channel<Unit>(Channel.CONFLATED)
    private val backoff = VpnStartBackoff()

    private var lastSkipReason: String? = null
    private var lastProfile: String? = null
    private var lastProfileValid = false

    fun start(context: Context, vpn: PrimaryVpn, recovery: VpnPolicyRecovery) {
        UnlockState.runWhenUnlocked(context.applicationContext) { unlocked ->
            scope.launch { watchCoreVpn(unlocked, vpn, recovery) }
        }
    }

    fun requestReconciliation() {
        vpnChanges.trySend(Unit)
    }

    private suspend fun watchCoreVpn(
        context: Context,
        vpn: PrimaryVpn,
        recovery: VpnPolicyRecovery,
    ) {
        while (true) {
            try {
                reconcileCore(context, vpn, recovery)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not reconcile the work-profile VPN: ${failure.describe()}", failure)
            } catch (failure: LinkageError) {
                Log.e(TAG, "could not load the VPN kernel while checking", failure)
            }
            if (withTimeoutOrNull(VPN_RETRY_MS) { vpnChanges.receive() } != null) backoff.reset()
        }
    }

    private suspend fun reconcileCore(
        context: Context,
        vpn: PrimaryVpn,
        recovery: VpnPolicyRecovery,
    ) {
        val wanted = vpn.policyIntent()
        if (wanted == null || !vpn.hasManagementAuthority()) {
            backoff.reset()
            if (VpnStartupPolicy.isLive(VpnController.state.value)) VpnController.stop(context)
            return
        }
        val stillCurrent = { vpn.canApplyPolicy(wanted) }
        val readiness = recovery.reconcile(wanted, stillCurrent) { current ->
            if (current != ProfileVpnReadiness.READY && VpnStartupPolicy.isLive(VpnController.state.value) &&
                stillCurrent()
            ) {
                VpnController.stop(context)
                backoff.reset()
            }
        }
        if (!wanted || readiness != ProfileVpnReadiness.READY) {
            backoff.reset()
            if (wanted) skip("Android VPN policy or authorization is not ready")
            return
        }
        vpn.withIntent { enabled ->
            if (enabled && vpn.canApplyPolicy(enabled)) startCore(context, vpn::canRun)
        }
    }

    private fun startCore(context: Context, canRun: () -> Boolean) {
        if (VpnStartupPolicy.isLive(VpnController.state.value)) {
            backoff.reset()
            return
        }
        if (backoff.waiting()) {
            skip("waiting before retrying a failed start")
            return
        }
        val store = ProfileStore(context)
        val text = try {
            store.read()
        } catch (failure: IOException) {
            Log.w(TAG, "could not read the mihomo profile: ${failure.describe()}", failure)
            skip("the mihomo profile cannot be read")
            return
        }
        if (!profileValid(store, text)) {
            skip("the mihomo profile is invalid")
            return
        }
        if (!canRun()) return
        lastSkipReason = null
        backoff.arm()
        Log.i(TAG, "starting the VPN")
        VpnController.start(context)
    }

    /** Validates [text] and caches the outcome, so a stable profile is parsed only once. */
    private fun profileValid(store: ProfileStore, text: String): Boolean {
        if (lastProfile == text) return lastProfileValid
        val valid = try {
            MihomoCore.validate(store.homeDir.absolutePath, text) == null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not validate the mihomo profile: ${failure.describe()}", failure)
            false
        } catch (failure: LinkageError) {
            Log.e(TAG, "could not load the mihomo kernel for validation", failure)
            false
        }
        lastProfile = text
        lastProfileValid = valid
        return valid
    }

    private fun skip(reason: String) {
        if (lastSkipReason == reason) return
        lastSkipReason = reason
        Log.i(TAG, "VPN not started: $reason")
    }
}
