package app.tekit.sharing.testfixture

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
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
        if (intent.action != SAVE_AUTO_ACTIVATION_OFF) return
        val tekit = context.applicationContext as TekitApplication
        val result = goAsync()
        scope.launch {
            try {
                check(tekit.role == RuntimeRole.PRIMARY && ManagementAuthority(tekit).primaryAllowed())
                check(VpnController.state.value == VpnState.Stopped)
                val runtime = tekit.primaryRuntime
                runtime.updateConfig { config ->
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
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
