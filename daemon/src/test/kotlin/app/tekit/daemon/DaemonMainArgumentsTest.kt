package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaemonMainArgumentsTest {
    @Test
    fun `no arguments keep the legacy daemon entrypoint for user zero`() {
        assertEquals(
            DaemonEntrypoint(StartMode.DAEMON, Endpoints.USER_ID),
            DaemonMain.parseEntrypoint(emptyArray()),
        )
    }

    @Test
    fun `boot without a user keeps the legacy user zero target`() {
        assertEquals(
            DaemonEntrypoint(StartMode.BOOT, Endpoints.USER_ID),
            DaemonMain.parseEntrypoint(arrayOf("boot")),
        )
    }

    @Test
    fun `an activation carries its target user`() {
        assertEquals(DaemonEntrypoint(StartMode.BOOT, 10), DaemonMain.parseEntrypoint(arrayOf("boot", "10")))
        assertEquals(DaemonEntrypoint(StartMode.DAEMON, 10), DaemonMain.parseEntrypoint(arrayOf("daemon", "10")))
    }

    @Test
    fun `malformed arguments are rejected`() {
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", "-1")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", "100000")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", "abc")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("other")))
        assertNull(DaemonMain.parseEntrypoint(arrayOf("boot", "10", "extra")))
    }
}
