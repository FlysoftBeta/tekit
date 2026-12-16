package app.tekit.daemon.profile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileUserTest {
    @Test
    fun flagsMapToTheProfileFacts() {
        val managedFlags = ProfileUser.FLAG_MANAGED_PROFILE or ProfileUser.FLAG_INITIALIZED
        val user = ProfileUser.fromFlags(10, managedFlags)

        assertTrue(user.managed)
        assertTrue(user.enabled)
        assertFalse(user.quietMode)
        assertTrue(user.initialized)

        val disabledQuiet = ProfileUser.fromFlags(
            11,
            ProfileUser.FLAG_MANAGED_PROFILE or ProfileUser.FLAG_DISABLED or ProfileUser.FLAG_QUIET_MODE,
        )
        assertTrue(disabledQuiet.managed)
        assertFalse(disabledQuiet.enabled)
        assertTrue(disabledQuiet.quietMode)
        assertFalse(disabledQuiet.initialized)
    }
}
