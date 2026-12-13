package app.tekit.daemon.ensure

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRestoreTriggerTest {
    @Test
    fun restoresWhenThePolicyTurnsTheVpnOff() {
        assertTrue(shouldRestoreVpn(previousEnabled = true, enabled = false))
    }

    @Test
    fun restoresOnTheFirstPushWhenTheDefaultPolicyWasEnabled() {
        assertTrue(shouldRestoreVpn(previousEnabled = null, enabled = false))
    }

    @Test
    fun keepsTheFailuresOfTheCurrentOffTransitionWithoutRestoringAgain() {
        assertFalse(shouldRestoreVpn(previousEnabled = false, enabled = false))
    }

    @Test
    fun doesNotRestoreWhenThePolicyTurnsTheVpnOn() {
        assertFalse(shouldRestoreVpn(previousEnabled = false, enabled = true))
    }

    @Test
    fun doesNotRestoreAnEnabledPolicyAfterAnEnabledOne() {
        assertFalse(shouldRestoreVpn(previousEnabled = true, enabled = true))
    }
}
