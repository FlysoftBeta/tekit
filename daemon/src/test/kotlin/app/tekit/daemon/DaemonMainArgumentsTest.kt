package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DaemonMainArgumentsTest {
    @Test
    fun `boot and daemon require a managed target user`() {
        assertEquals(10, DaemonMain.parseTargetUserId(arrayOf("boot", "10")))
        assertEquals(10, DaemonMain.parseTargetUserId(arrayOf("daemon", "10")))
    }

    @Test
    fun `the main user is not a daemon target`() {
        assertNull(DaemonMain.parseTargetUserId(arrayOf("boot", Endpoints.USER_ID.toString())))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("daemon", Endpoints.USER_ID.toString())))
    }

    @Test
    fun `a command without a user is rejected`() {
        assertNull(DaemonMain.parseTargetUserId(emptyArray()))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("boot")))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("daemon")))
    }

    @Test
    fun `both commands reject noncanonical user IDs`() {
        for (command in listOf("boot", "daemon")) {
            for (userId in listOf("+10", "010", "10 ", "１０")) {
                assertNull(DaemonMain.parseTargetUserId(arrayOf(command, userId)))
            }
        }
    }

    @Test
    fun `malformed arguments are rejected`() {
        assertNull(DaemonMain.parseTargetUserId(arrayOf("boot", "-1")))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("boot", (Endpoints.MAX_USER_ID + 1).toString())))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("boot", "abc")))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("other")))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("other", "10")))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("boot", "10", "extra")))
        assertNull(DaemonMain.parseTargetUserId(arrayOf("10")))
    }
}
