package app.tekit.companion.activation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationMirrorTest {
    @Test
    fun aMissingMirrorDisablesAutomaticActivation() {
        assertFalse(autoActivationFromMirror(null))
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
    fun anUnknownMirrorDisablesAutomaticActivation() {
        assertFalse(autoActivationFromMirror(""))
        assertFalse(autoActivationFromMirror("true"))
        assertFalse(autoActivationFromMirror("2"))
    }
}
