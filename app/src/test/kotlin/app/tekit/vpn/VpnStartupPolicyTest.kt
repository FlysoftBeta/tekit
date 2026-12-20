package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnStartupPolicyTest {
    private val running = VpnState.Running("forwarder", "", 0)

    @Test
    fun `starts when the live preference is on and local VPN policy is ready`() {
        assertEquals(ForwarderAction.START, action(true, true, VpnState.Stopped))
        assertEquals(ForwarderAction.NONE, action(true, true, VpnState.Starting))
        assertEquals(ForwarderAction.NONE, action(true, true, running))
    }

    @Test
    fun `loss of the live preference stops an active forwarder`() {
        assertEquals(ForwarderAction.STOP, action(null, true, running))
        assertEquals(ForwarderAction.STOP, action(null, true, VpnState.Starting))
        assertEquals(ForwarderAction.NONE, action(null, true, VpnState.Stopped))
    }

    @Test
    fun `requires authorization and lockdown when the live preference is on`() {
        assertEquals(ForwarderAction.NONE, action(true, false, VpnState.Stopped))
        assertEquals(ForwarderAction.STOP, action(true, false, running))
    }

    @Test
    fun `an explicit off preference stops an active forwarder`() {
        assertEquals(ForwarderAction.STOP, action(false, true, running))
        assertEquals(ForwarderAction.NONE, action(false, true, VpnState.Stopped))
    }

    private fun action(wanted: Boolean?, androidAllowsVpn: Boolean, state: VpnState) =
        VpnStartupPolicy.followForwarder(wanted, androidAllowsVpn, state)
}
