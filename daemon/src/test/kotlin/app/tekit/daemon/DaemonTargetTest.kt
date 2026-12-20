package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonTargetTest {
    @Test
    fun `only a managed profile user is a daemon target`() {
        assertFalse(DaemonTarget.isValid(Endpoints.USER_ID))
        assertFalse(DaemonTarget.isValid(-1))
        assertFalse(DaemonTarget.isValid(Endpoints.MAX_USER_ID + 1))
        assertTrue(DaemonTarget.isValid(1))
        assertTrue(DaemonTarget.isValid(Endpoints.MAX_USER_ID))
    }

    @Test
    fun `the main user is rejected before startup`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonTarget.requireValid(Endpoints.USER_ID)
        }
        assertEquals(10, DaemonTarget.requireValid(10))
    }

    @Test
    fun `startup requires the configured managed profile`() {
        DaemonTarget.requireConfiguredProfile(10, "10")
        assertThrows(IllegalArgumentException::class.java) {
            DaemonTarget.requireConfiguredProfile(11, "10")
        }
    }

    @Test
    fun `startup rejects missing or malformed profile settings`() {
        for (profileSetting in listOf(null, "", "0", "010", "garbage")) {
            assertThrows(IllegalStateException::class.java) {
                DaemonTarget.requireConfiguredProfile(10, profileSetting)
            }
        }
    }
}
