package app.tekit.companion

import app.tekit.vpn.ForwarderAction
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnStartupPolicy
import app.tekit.vpn.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionVpnPolicyTest {
    private val ownPackage = "app.tekit"

    @Test
    fun `user policy and VPN authorization let Companion start forwarding`() {
        val readiness = companionVpnReadiness(ownPackage, ownPackage, lockdown = true, wanted = true) { configured ->
            assertTrue(configured)
            true
        }
        assertEquals(ProfileVpnReadiness.READY, readiness)
        assertEquals(
            ForwarderAction.START,
            VpnStartupPolicy.followForwarder(true, readiness == ProfileVpnReadiness.READY, VpnState.Stopped),
        )
    }

    @Test
    fun `fresh Companion needs Android consent before configuring policy`() {
        assertEquals(
            ProfileVpnReadiness.NEEDS_AUTHORIZATION,
            companionVpnReadiness(ownPackage, null, lockdown = false, wanted = true) { configured ->
                assertFalse(configured)
                false
            },
        )
    }

    @Test
    fun `authorization does not substitute for always-on and lockdown`() {
        for (selectedPackage in listOf(null, ownPackage)) {
            assertEquals(
                ProfileVpnReadiness.NEEDS_CONFIGURATION,
                companionVpnReadiness(ownPackage, selectedPackage, lockdown = false, wanted = true) { configured ->
                    assertFalse(configured)
                    true
                },
            )
        }
    }

    @Test
    fun `policy alone cannot replace revoked authorization`() {
        assertEquals(
            ProfileVpnReadiness.NEEDS_AUTHORIZATION,
            companionVpnReadiness(ownPackage, ownPackage, lockdown = true, wanted = true) { configured ->
                assertTrue(configured)
                false
            },
        )
    }

    @Test
    fun `Companion reports a different always-on provider without probing consent`() {
        assertEquals(
            ProfileVpnReadiness.OTHER_PACKAGE,
            companionVpnReadiness(ownPackage, "other.vpn", lockdown = true, wanted = true, ::unexpectedConsent),
        )
    }

    @Test
    fun `turning off forwarding reports user policy still in effect until cleared in Android Settings`() {
        assertEquals(
            ProfileVpnReadiness.NEEDS_CLEAR,
            companionVpnReadiness(ownPackage, ownPackage, lockdown = true, wanted = false, ::unexpectedConsent),
        )
        assertEquals(
            ProfileVpnReadiness.INACTIVE,
            companionVpnReadiness(ownPackage, null, lockdown = false, wanted = false, ::unexpectedConsent),
        )
    }

    private fun unexpectedConsent(configured: Boolean): Boolean = error("Unexpected VPN consent query: $configured")
}
