package app.tekit.ui

import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRecoveryTest {
    @Test
    fun `Primary can start or retry only when VPN is wanted and stopped or failed with ready policy`() {
        val ready = ProfileVpnReadiness.READY
        assertTrue(canRetryPrimaryVpn(true, ready, VpnState.Stopped))
        assertTrue(canRetryPrimaryVpn(true, ready, VpnState.Failed("VPN startup failed")))
        assertFalse(canRetryPrimaryVpn(false, ready, VpnState.Stopped))
        assertFalse(canRetryPrimaryVpn(true, ready, VpnState.Starting))
        assertFalse(canRetryPrimaryVpn(true, ready, VpnState.Running("core", "", 0)))
    }

    @Test
    fun `Primary cannot start while Android VPN policy is blocked`() {
        val retryableReadiness = ProfileVpnReadiness.entries.filter {
            canRetryPrimaryVpn(true, it, VpnState.Stopped)
        }
        assertEquals(listOf(ProfileVpnReadiness.READY), retryableReadiness)
    }

    @Test
    fun `disconnected intent hides VPN consent and conditional settings recovery`() {
        for (readiness in ProfileVpnReadiness.entries) {
            assertNull(vpnRecoveryAction(null, readiness))
        }
    }

    @Test
    fun `disabled intent offers settings when clearing local policy needs manual help`() {
        val recovery = ProfileVpnReadiness.entries.filter { vpnRecoveryAction(false, it) == VpnRecoveryAction.SETTINGS }
        assertEquals(
            listOf(ProfileVpnReadiness.NEEDS_ADMIN_TO_DISABLE, ProfileVpnReadiness.NEEDS_CLEAR, ProfileVpnReadiness.UNAVAILABLE),
            recovery,
        )
    }

    @Test
    fun `only missing authorization offers the Android consent prompt`() {
        val consentStates = ProfileVpnReadiness.entries.filter {
            vpnRecoveryAction(true, it) == VpnRecoveryAction.CONSENT_AND_SETTINGS
        }
        assertEquals(listOf(ProfileVpnReadiness.NEEDS_AUTHORIZATION), consentStates)
    }

    @Test
    fun `policy configuration another VPN and unreadable policy offer Android settings`() {
        val settingsStates = ProfileVpnReadiness.entries.filter {
            vpnRecoveryAction(true, it) == VpnRecoveryAction.SETTINGS
        }
        assertEquals(
            listOf(
                ProfileVpnReadiness.OTHER_PACKAGE,
                ProfileVpnReadiness.NEEDS_CONFIGURATION,
                ProfileVpnReadiness.UNAVAILABLE,
            ),
            settingsStates,
        )
    }
}
