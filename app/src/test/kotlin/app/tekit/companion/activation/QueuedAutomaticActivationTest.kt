package app.tekit.companion.activation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueuedAutomaticActivationTest {
    @Test
    fun lossOfOriginalConnectionCancelsQueuedActivationWithEnabledPreferences() {
        assertTrue(authorized())
        assertFalse(authorized(primaryConnectionIsLive = false))
    }

    @Test
    fun lostOrDisabledPrimaryPreferenceCancelsQueuedActivation() {
        assertFalse(authorized(primaryAutoActivation = null))
        assertFalse(authorized(primaryAutoActivation = false))
    }

    @Test
    fun lostCompanionAuthorityCancelsQueuedActivation() {
        assertFalse(authorized(companionAllowed = false))
    }

    @Test
    fun aChangedOrMissingProfileCancelsQueuedActivation() {
        assertFalse(authorized(selectedProfile = 11))
        assertFalse(authorized(selectedProfile = null))
    }

    private fun authorized(
        companionAllowed: Boolean = true,
        selectedProfile: Int? = 10,
        primaryAutoActivation: Boolean? = true,
        primaryConnectionIsLive: Boolean = true,
    ): Boolean = queuedActivationStillAuthorized(
        companionAllowed = companionAllowed,
        requestedProfile = 10,
        selectedProfile = selectedProfile,
        primaryAutoActivation = primaryAutoActivation,
        primaryConnectionIsLive = primaryConnectionIsLive,
    )
}
