package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileUserTest {
    @Test
    fun onlyTheManagedFlagDeterminesProfileType() {
        val disabledQuietFlags = 0x40 or 0x80
        assertEquals(ProfileUser(10, managed = true), ProfileUser.fromFlags(10, 0x20))
        assertEquals(ProfileUser(10, managed = true), ProfileUser.fromFlags(10, 0x20 or disabledQuietFlags))
        assertEquals(ProfileUser(11, managed = false), ProfileUser.fromFlags(11, disabledQuietFlags))
    }
}
