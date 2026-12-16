package app.tekit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationMirrorTest {
    @Test
    fun aMissingMirrorUsesTheEnabledDefault() {
        assertTrue(autoActivationFromMirror(null))
    }

    @Test
    fun zeroDisablesAutomaticActivation() {
        assertFalse(autoActivationFromMirror("0"))
    }

    @Test
    fun oneEnablesAutomaticActivation() {
        assertTrue(autoActivationFromMirror("1"))
    }

    @Test
    fun anUnrecognisedMirrorUsesTheEnabledDefault() {
        assertTrue(autoActivationFromMirror("true"))
    }
}
