package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class DaemonReplaceCommandTest {
    private val sourceDir = "/data/app/~~abc==/app.tekit-xyz==/base.apk"

    @Test
    fun `submits app_process directly with replace`() {
        val command = DaemonReplaceChannel.command(sourceDir)
        assertEquals(
            "/system/bin/app_process -Djava.class.path=$sourceDir /system/bin " +
                "--nice-name=tekit-daemon app.tekit.daemon.DaemonMain --replace",
            command,
        )
        assertFalse(command.contains("/system/bin/sh"))
    }

    @Test
    fun `rejects a source directory with whitespace`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonReplaceChannel.command("/data/app/a b/base.apk")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DaemonReplaceChannel.command("/data/app/a\nb/base.apk")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DaemonReplaceChannel.command("  ")
        }
    }
}
