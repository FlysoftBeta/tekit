package app.tekit.client

import org.junit.Assert.assertEquals
import org.junit.Test

class DaemonPresenceTest {
    @Test
    fun onlyARefusedConnectProvesThatNoDaemonExists() {
        assertEquals(DaemonPresence.ABSENT, DaemonPresence.of("Connection refused"))
        assertEquals(DaemonPresence.PRESENT, DaemonPresence.of("Permission denied"))
        assertEquals(DaemonPresence.UNKNOWN, DaemonPresence.of("Try again"))
        assertEquals(DaemonPresence.UNKNOWN, DaemonPresence.of(null))
    }
}
