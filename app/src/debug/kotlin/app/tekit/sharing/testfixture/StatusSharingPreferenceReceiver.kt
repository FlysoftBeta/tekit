package app.tekit.sharing.testfixture

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.ui.ManagementUiAuthority
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState

/** Saves the fixture preference while the Companion's sharing page stays in the foreground. */
class StatusSharingPreferenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SAVE_AUTO_ACTIVATION_OFF) return
        val tekit = context.applicationContext as TekitApplication
        check(tekit.role == RuntimeRole.PRIMARY && ManagementUiAuthority(context).primaryAllowed())
        check(VpnController.state.value == VpnState.Stopped)
        tekit.primaryRuntime.persistState { state ->
            check(state.config.autoActivation && !state.vpnWanted) {
                "Expected auto activation enabled and VPN disabled in the saved test preferences"
            }
            state.copy(config = state.config.copy(autoActivation = false))
        }
        resultCode = Activity.RESULT_OK
    }

    internal companion object {
        const val SAVE_AUTO_ACTIVATION_OFF = "app.tekit.test.SAVE_AUTO_ACTIVATION_OFF"
    }
}
