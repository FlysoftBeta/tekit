package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Test

/** Locks the request byte to the daemon's `DaemonLock.ATTACH_REQUEST` wire contract. */
class DaemonProbeTest {
    @Test
    fun attachRequestMatchesTheDaemonProtocol() {
        assertEquals(0x41, DaemonProbe.ATTACH_REQUEST.toInt())
    }
}
