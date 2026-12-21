package app.tekit.sharing.testfixture

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnProcessMode
import app.tekit.vpn.VpnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.ServerSocket

/** Drives the Primary VPN switch and runs bounded checks against the live VPN. */
class VpnPolicySmokeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (!isOrderedBroadcast || intent.data != null || intent.extras != null) return
        if (action != START && action != DISABLE && action != READ && action != CHECK_OWNERS) return

        val pending = goAsync()
        scope.launch {
            try {
                runAction(context.applicationContext as TekitApplication, action, pending)
            } catch (failure: Exception) {
                pending.reject(failure.javaClass.simpleName)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun runAction(app: TekitApplication, action: String, result: PendingResult) {
        if (!isVpnPolicySmokeEmulator()) return result.reject("unsupported-emulator")
        if (app.role != RuntimeRole.PRIMARY || VpnProcessMode.current != VpnProcessMode.CORE ||
            !hasVpnSmokeProfileOwner(app) || !ManagementAuthority(app).primaryAllowed()
        ) return result.reject("primary-authority")
        val runtime = app.primaryRuntime
        // A read broadcast can be the first request in a fresh Primary process.
        withTimeoutOrNull(CONFIG_TIMEOUT_MS) {
            while (!runtime.configLoaded) delay(25)
        } ?: return result.reject("primary-config-unavailable")

        when (action) {
            START -> {
                val before = readVpnPolicySmokeState(app, runtime.state.vpnWanted)
                if (before != VpnPolicySmokeState.expected(false)) return result.reject(before.report())
                runtime.vpn.setWanted(true)
            }
            DISABLE -> runtime.vpn.setWanted(false)
            CHECK_OWNERS -> {
                val state = readVpnPolicySmokeState(app, runtime.state.vpnWanted)
                if (state != VpnPolicySmokeState.expected(true)) return result.reject(state.report())
                val listener = ServerSocket(0, 1, VPN_OWNER_SMOKE_ADDRESS)
                result.resultData = listener.localPort.toString()
                result.resultCode = Activity.RESULT_OK
                scope.launch { serveVpnOwnerSmoke(app, listener) }
                return
            }
        }

        if (action != READ) {
            val wanted = action == START
            val saved = withTimeoutOrNull(INTENT_TIMEOUT_MS) {
                runtime.snapshotFlow.first { it.state.vpnWanted == wanted }
            }
            if (saved == null) return result.reject("intent-not-saved")
        } else {
            result.resultData = readVpnPolicySmokeState(app, runtime.state.vpnWanted).report()
        }
        result.resultCode = Activity.RESULT_OK
    }

    private fun PendingResult.reject(reason: String) {
        resultData = reason
        resultCode = Activity.RESULT_CANCELED
    }

    internal companion object {
        const val START = "app.tekit.test.START_VPN_SMOKE"
        const val DISABLE = "app.tekit.test.DISABLE_VPN_SMOKE"
        const val READ = "app.tekit.test.READ_VPN_SMOKE"
        const val CHECK_OWNERS = "app.tekit.test.CHECK_VPN_SMOKE_OWNERS"
        private const val CONFIG_TIMEOUT_MS = 3_000L
        private const val INTENT_TIMEOUT_MS = 5_000L
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

internal fun isVpnPolicySmokeEmulator(): Boolean = Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
    Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" && (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")

internal fun hasVpnSmokeProfileOwner(context: Context): Boolean =
    context.getSystemService(DevicePolicyManager::class.java)?.isProfileOwnerApp(context.packageName) == true

internal fun readVpnPolicySmokeState(context: Context, wanted: Boolean?): VpnPolicySmokeState {
    val policy = ProfileVpnPolicy(context)
    val readiness = if (wanted == false) policy.readiness(false) else policy.readiness()
    return VpnPolicySmokeState(
        wanted = wanted,
        readiness = readiness,
        service = when (VpnController.state.value) {
            VpnState.Starting -> "Starting"
            VpnState.Stopped -> "Stopped"
            is VpnState.Running -> "Running"
            is VpnState.Failed -> "Failed"
        },
        connected = if (VpnProcessMode.current == VpnProcessMode.CORE) {
            (context.applicationContext as TekitApplication).primaryRuntime.companionSession.value != null
        } else {
            wanted != null
        },
    )
}

internal data class VpnPolicySmokeState(
    val wanted: Boolean?,
    val readiness: ProfileVpnReadiness,
    val service: String,
    val connected: Boolean,
) {
    fun report(): String = "wanted=$wanted readiness=$readiness service=$service connected=$connected"

    companion object {
        fun expected(wanted: Boolean) = VpnPolicySmokeState(
            wanted = wanted,
            readiness = if (wanted) ProfileVpnReadiness.READY else ProfileVpnReadiness.INACTIVE,
            service = if (wanted) "Running" else "Stopped",
            connected = true,
        )
    }
}
