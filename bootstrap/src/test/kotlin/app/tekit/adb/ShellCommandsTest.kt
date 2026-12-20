package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellCommandsTest {
    @Test
    fun looksUpAProcessByExactName() {
        assertEquals(
            listOf("/system/bin/pidof", "tekit-daemon"),
            ShellCommands.pidofArgs(Endpoints.DAEMON_NICE_NAME),
        )
    }
}
