package app.tekit.sharing.testfixture

import android.app.Activity
import android.os.Bundle
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.ui.ManagementUiAuthority
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnProcessMode
import app.tekit.vpn.VpnState

/** Opens the real VPN confirmation route from the Primary process with VPN disabled. */
class PrimaryVpnPairingLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tekit = application as TekitApplication
        check(tekit.role == RuntimeRole.PRIMARY && ManagementUiAuthority(this).primaryAllowed())
        check(VpnProcessMode.current == VpnProcessMode.CORE)
        check(tekit.primaryRuntime.configLoaded && !tekit.primaryRuntime.state.vpnWanted &&
            VpnController.state.value == VpnState.Stopped
        ) { "The test requires a ready Primary with VPN disabled" }
        startActivity(ProfileVpnPolicy(this).pairingIntent())
        finish()
    }
}
