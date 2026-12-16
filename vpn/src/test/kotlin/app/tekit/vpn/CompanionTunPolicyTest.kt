package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionTunPolicyTest {
    @Test
    fun keepsTheSecondTunWhenTheChannelIsUnavailable() {
        assertEquals(CompanionTunAction.Keep, companionTunAction(false, null))
        assertEquals(CompanionTunAction.Keep, companionTunAction(true, null))
    }

    @Test
    fun keepsNoSecondTunWhenNoneIsAttachedAndNoneIsOffered() {
        assertEquals(CompanionTunAction.Keep, companionTunAction(false, false))
    }

    @Test
    fun attachesTheOfferedDescriptorWhenNoSecondTunIsAttached() {
        assertEquals(CompanionTunAction.Attach, companionTunAction(false, true))
    }

    @Test
    fun discardsTheOfferedDescriptorWhenASecondTunIsAlreadyAttached() {
        assertEquals(CompanionTunAction.Discard, companionTunAction(true, true))
    }

    @Test
    fun detachesTheSecondTunWhenTheChannelHoldsNone() {
        assertEquals(CompanionTunAction.Detach, companionTunAction(true, false))
    }

    @Test
    fun detectsWhetherTheCoreHasAForwardTunDescriptor() {
        assertFalse(hasForwardTun(null))
        assertTrue(hasForwardTun(7))
    }

    @Test
    fun theForwarderModeDefaultsToTheCoreRole() {
        assertFalse(VpnProcessMode.forwarder)
        VpnProcessMode.forwarder = true
        try {
            assertTrue(VpnProcessMode.forwarder)
        } finally {
            VpnProcessMode.forwarder = false
        }
    }

    @Test
    fun backoffGrowsAndStopsAtTheCap() {
        assertEquals(10_000L, nextBackoff(5_000L, 60_000L))
        assertEquals(60_000L, nextBackoff(40_000L, 60_000L))
        assertEquals(60_000L, nextBackoff(60_000L, 60_000L))
    }
}
