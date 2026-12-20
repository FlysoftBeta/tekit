package app.tekit.companion.activation

import org.junit.Assert.assertFalse
import org.junit.Test

class QueuedAutomaticActivationTest {
    @Test
    fun lostCompanionAuthorityCancelsQueuedActivation() {
        assertFalse(authorized(companionAllowed = false))
    }

    @Test
    fun aChangedOrMissingProfileCancelsQueuedActivation() {
        assertFalse(authorized(selectedProfile = 11))
        assertFalse(authorized(selectedProfile = null))
    }

    @Test
    fun aDisabledOrUnreadableMirrorCancelsQueuedActivation() {
        assertFalse(authorized(mirror = "0"))
        assertFalse(authorized(mirror = null))
    }

    private fun authorized(
        companionAllowed: Boolean = true,
        selectedProfile: Int? = 10,
        mirror: String? = "1",
    ): Boolean = queuedActivationStillAuthorized(
        companionAllowed = companionAllowed,
        requestedProfile = 10,
        selectedProfile = selectedProfile,
        mirror = mirror,
    )
}
