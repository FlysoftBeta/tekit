package app.tekit.daemon

import app.tekit.daemon.profile.ProfileUser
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
    fun `selection rejects a changed or removed profile pointer`() {
        val profiles = listOf(ProfileUser(10, managed = true), ProfileUser(11, managed = true))
        var profileSetting: String? = "10"
        val readProfileSetting = { profileSetting }

        DaemonTarget.requireSelected(10, profiles, readProfileSetting)

        profileSetting = "11"
        assertThrows(IllegalArgumentException::class.java) {
            DaemonTarget.requireSelected(10, profiles, readProfileSetting)
        }

        profileSetting = null
        assertThrows(IllegalStateException::class.java) {
            DaemonTarget.requireSelected(10, profiles, readProfileSetting)
        }
    }

    @Test
    fun `selection rejects malformed profile settings`() {
        val profiles = listOf(ProfileUser(10, managed = true))
        for (profileSetting in listOf("", "0", "010", "garbage")) {
            assertThrows(IllegalStateException::class.java) {
                DaemonTarget.requireSelected(10, profiles) { profileSetting }
            }
        }
    }

    @Test
    fun `selection requires managed profile membership before reading the pointer`() {
        val otherProfile = ProfileUser(11, managed = true)
        val profileGroups = listOf(
            listOf(otherProfile),
            listOf(ProfileUser(10, managed = false), otherProfile),
        )
        for (profiles in profileGroups) {
            assertThrows(IllegalArgumentException::class.java) {
                DaemonTarget.requireSelected(10, profiles) {
                    throw AssertionError("the pointer was read before checking profile membership")
                }
            }
        }
    }
}
