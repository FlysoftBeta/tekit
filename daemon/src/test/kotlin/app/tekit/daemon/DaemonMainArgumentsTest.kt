package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaemonMainArgumentsTest {
    @Test
    fun `boot and daemon require a managed target user`() {
        assertEquals(
            DaemonEntrypoint(StartMode.BOOT, 10),
            DaemonMain.parseEntrypoint(arrayOf("boot", "10")),
        )
        assertEquals(
            DaemonEntrypoint(StartMode.DAEMON, 10),
            DaemonMain.parseEntrypoint(arrayOf("daemon", "10")),
        )
    }

    @Test
    fun `the main user is not a daemon target`() {
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", Endpoints.USER_ID.toString())))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("daemon", Endpoints.USER_ID.toString())))
    }

    @Test
    fun `a mode without a user is rejected`() {
        assertNull(DaemonMain.parseEntrypoint(emptyArray()))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("daemon")))
    }

    @Test
    fun `malformed arguments are rejected`() {
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", "-1")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", (Endpoints.MAX_USER_ID + 1).toString())))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", "abc")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("other")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("other", "10")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", "10", "extra")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("10")))
    }
}
