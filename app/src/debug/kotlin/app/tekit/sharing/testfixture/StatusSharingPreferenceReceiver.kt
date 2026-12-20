package app.tekit.sharing.testfixture

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.state.DockOpenMode
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Saves the fixture preference while the Companion's sharing page stays in the foreground. */
class StatusSharingPreferenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SAVE_AUTO_ACTIVATION_OFF && intent.action != SELECT_DOCK_HOME) return
        val tekit = context.applicationContext as TekitApplication
        val result = goAsync()
        scope.launch {
            try {
                check(tekit.role == RuntimeRole.PRIMARY && ManagementAuthority(tekit).primaryAllowed())
                val runtime = tekit.primaryRuntime
                if (intent.action == SELECT_DOCK_HOME) {
                    runtime.setDockOpenMode(DockOpenMode.HOME)
                } else runtime.updateConfig { config ->
                    check(VpnController.state.value == VpnState.Stopped)
                    check(config.autoActivation && !runtime.state.vpnWanted) {
                        "Expected auto activation enabled and VPN disabled in the saved test preferences"
                    }
                    config.copy(autoActivation = false)
                }
                result.resultCode = Activity.RESULT_OK
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                result.resultCode = Activity.RESULT_CANCELED
                result.resultData = failure.message
            } finally {
                result.finish()
            }
        }
    }

    internal companion object {
        const val SAVE_AUTO_ACTIVATION_OFF = "app.tekit.test.SAVE_AUTO_ACTIVATION_OFF"
        const val SELECT_DOCK_HOME = "app.tekit.test.SELECT_DOCK_HOME"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
