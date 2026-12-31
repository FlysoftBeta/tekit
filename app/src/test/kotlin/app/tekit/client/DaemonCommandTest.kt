package app.tekit.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class DaemonCommandTest {
    private val sourceDir = "/data/app/~~abc==/app.tekit-xyz==/base.apk"

    @Test
    fun `builds a literal app_process command without a shell script`() {
        assertEquals(
            "/system/bin/app_process -Djava.class.path=$sourceDir /system/bin " +
                "--nice-name=tekit-daemon app.tekit.daemon.DaemonMain",
            DaemonCommand.main(sourceDir),
        )
    }

    @Test
    fun `appends replace and jump flags for companion activation`() {
        assertEquals(
            "/system/bin/app_process -Djava.class.path=$sourceDir /system/bin " +
                "--nice-name=tekit-daemon app.tekit.daemon.DaemonMain --replace --jump-engineermode",
            DaemonCommand.companion(sourceDir),
        )
    }

    @Test
    fun `passes extra arguments`() {
        assertEquals(
            "/system/bin/app_process -Djava.class.path=$sourceDir /system/bin " +
                "--nice-name=tekit-daemon app.tekit.daemon.DaemonMain --replace",
            DaemonCommand.command(sourceDir, "--replace"),
        )
    }

    @Test
    fun `keeps a single quote in the source directory literal`() {
        val quoteDir = "/data/app/a'b/base.apk"
        val command = DaemonCommand.main(quoteDir)
        assertEquals(
            "/system/bin/app_process -Djava.class.path=$quoteDir /system/bin " +
                "--nice-name=tekit-daemon app.tekit.daemon.DaemonMain",
            command,
        )
        assertFalse(command.contains("/system/bin/sh"))
        assertFalse(command.contains("'\\''"))
    }

    @Test
    fun `rejects a blank source directory`() {
        assertThrows(IllegalArgumentException::class.java) { DaemonCommand.main("  ") }
        assertThrows(IllegalArgumentException::class.java) { DaemonCommand.main("") }
    }

    @Test
    fun `rejects a source directory containing whitespace`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonCommand.main("/data/app/a b/base.apk")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DaemonCommand.main("/data/app/a\nb/base.apk")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DaemonCommand.companion("/data/app/a\tb/base.apk")
        }
    }

    @Test
    fun `keeps the scripts directory for the log buffer`() {
        assertEquals("/sdcard/tekit", DaemonCommand.SCRIPT_DIR)
    }
}
