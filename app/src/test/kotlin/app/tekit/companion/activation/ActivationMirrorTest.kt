package app.tekit.companion.activation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationMirrorTest {
    @Test
    fun anEnabledMirrorCannotOverrideAPrimaryOptOut() {
        assertFalse(automaticActivationAllowedByPreferences("1", false))
    }

    @Test
    fun anEnabledMirrorCannotSubstituteForUnavailablePreferences() {
        assertFalse(automaticActivationAllowedByPreferences("1", null))
    }

    @Test
    fun bothValuesMustBeExplicitlyEnabled() {
        assertTrue(automaticActivationAllowedByPreferences("1", true))
    }

    @Test
    fun aSavedPreferenceCannotOverrideAMissingDisabledOrInvalidMirror() {
        for (mirror in listOf(null, "0", "", "true", "2")) {
            assertFalse(automaticActivationAllowedByPreferences(mirror, true))
        }
    }
}
