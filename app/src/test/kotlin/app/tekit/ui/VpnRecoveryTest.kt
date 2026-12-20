package app.tekit.ui

import app.tekit.vpn.ProfileVpnReadiness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VpnRecoveryTest {
    @Test
    fun `disabled and disconnected intent hide VPN recovery`() {
        for (readiness in ProfileVpnReadiness.entries) {
            assertNull(vpnRecoveryAction(false, readiness))
            assertNull(vpnRecoveryAction(null, readiness))
        }
    }

    @Test
    fun `only missing authorization offers the Android consent prompt`() {
        val consentStates = ProfileVpnReadiness.entries.filter {
            vpnRecoveryAction(true, it) == VpnRecoveryAction.CONSENT_AND_SETTINGS
        }
        assertEquals(listOf(ProfileVpnReadiness.NEEDS_AUTHORIZATION), consentStates)
    }

    @Test
    fun `policy configuration and another VPN offer Android settings`() {
        assertEquals(VpnRecoveryAction.SETTINGS, vpnRecoveryAction(true, ProfileVpnReadiness.NEEDS_CONFIGURATION))
        assertEquals(VpnRecoveryAction.SETTINGS, vpnRecoveryAction(true, ProfileVpnReadiness.OTHER_PACKAGE))
        assertNull(vpnRecoveryAction(true, ProfileVpnReadiness.READY))
    }
}
