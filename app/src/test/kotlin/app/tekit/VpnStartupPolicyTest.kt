package app.tekit

import app.tekit.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Test

class VpnStartupPolicyTest {
    private val running = VpnState.Running("forwarder", "", 0)

    @Test
    fun `starts when local VPN policy and the cross-profile session are ready`() {
        assertEquals(ForwarderAction.START, action(true, true, true, VpnState.Stopped))
        assertEquals(ForwarderAction.NONE, action(true, true, true, VpnState.Starting))
        assertEquals(ForwarderAction.NONE, action(true, true, true, running))
    }

    @Test
    fun `stops the forwarder when the profile session is lost`() {
        assertEquals(ForwarderAction.STOP, action(null, true, false, running))
        assertEquals(ForwarderAction.NONE, action(null, true, false, VpnState.Stopped))
    }

    @Test
    fun `requires authorization and lockdown even with an active pairing`() {
        assertEquals(ForwarderAction.NONE, action(true, false, true, VpnState.Stopped))
        assertEquals(ForwarderAction.STOP, action(true, false, true, running))
    }

    @Test
    fun `confirmed off stops while unknown intent leaves a paired service alone`() {
        assertEquals(ForwarderAction.STOP, action(false, true, true, running))
        assertEquals(ForwarderAction.NONE, action(null, true, true, running))
        assertEquals(ForwarderAction.NONE, action(null, true, true, VpnState.Stopped))
    }

    private fun action(wanted: Boolean?, androidAllowsVpn: Boolean, paired: Boolean, state: VpnState) =
        VpnStartupPolicy.followForwarder(wanted, androidAllowsVpn, paired, state)
}
