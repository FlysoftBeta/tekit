package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DaemonProcessArgumentsTest {
    @Test
    fun `the replacement runs daemon with the target user last`() {
        val args = daemonProcessArguments(10)

        assertEquals(
            listOf(
                "/system/bin/app_process",
                "/system/bin",
                "--nice-name=${Endpoints.DAEMON_NICE_NAME}",
                "app.tekit.daemon.DaemonMain",
                "daemon",
                "10",
            ),
            args,
        )
        assertEquals("10", args.last())
    }

    @Test
    fun `the replacement arguments name the daemon entrypoint for the target user`() {
        val args = daemonProcessArguments(10)

        assertEquals(
            DaemonEntrypoint(StartMode.DAEMON, 10),
            DaemonMain.parseEntrypoint(args.drop(4).toTypedArray()),
        )
    }

    @Test
    fun `the main user cannot be the replacement target`() {
        assertThrows(IllegalArgumentException::class.java) {
            daemonProcessArguments(Endpoints.USER_ID)
        }
    }
}
