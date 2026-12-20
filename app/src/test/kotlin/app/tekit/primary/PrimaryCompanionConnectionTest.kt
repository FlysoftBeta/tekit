package app.tekit.primary

import app.tekit.ManagementAuthority
import app.tekit.vpn.CrossProfileVpnState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryCompanionConnectionTest {
    @Test
    fun `connecting Companion requires the selected profile and management authority`() {
        var selectedProfile: Int? = 10
        var hasPolicyAuthority = true
        fun canConnect() = PrimaryCompanionConnection.canConnect(
            primaryAllowed = { ManagementAuthority.primaryAllowed(10, { selectedProfile }, { hasPolicyAuthority }) },
            vpnSession = { CrossProfileVpnState.Disconnected },
        )

        assertTrue(canConnect())
        selectedProfile = 11
        assertFalse(canConnect())
        selectedProfile = 10
        hasPolicyAuthority = false
        assertFalse(canConnect())
    }

    @Test
    fun `an active or pending VPN session blocks another Companion handoff`() {
        var session = CrossProfileVpnState.Disconnected
        fun canConnect() = PrimaryCompanionConnection.canConnect(primaryAllowed = { true }, vpnSession = { session })

        assertTrue(canConnect())
        session = CrossProfileVpnState.Connecting
        assertFalse(canConnect())
        session = CrossProfileVpnState.Connected
        assertFalse(canConnect())
    }
}
