package app.tekit.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DaemonCommandTest {
    @Test
    fun `writes a shell script that exports CLASSPATH and execs the daemon`() {
        assertEquals(
            """
            #!/system/bin/sh
            CLASSPATH='/data/app/~~abc==/app.tekit-xyz==/base.apk'
            export CLASSPATH
            exec /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot
            """.trimIndent() + "\n",
            DaemonCommand.script("/data/app/~~abc==/app.tekit-xyz==/base.apk"),
        )
    }

    @Test
    fun `escapes a single quote in the source directory`() {
        assertEquals(
            """
            #!/system/bin/sh
            CLASSPATH='/data/app/a'\''b/base.apk'
            export CLASSPATH
            exec /system/bin/app_process /system/bin --nice-name=tekit-daemon app.tekit.daemon.DaemonMain boot
            """.trimIndent() + "\n",
            DaemonCommand.script("/data/app/a'b/base.apk"),
        )
    }

    @Test
    fun `submits only the script invocation on the page`() {
        assertEquals("/system/bin/sh /sdcard/tekit/daemon.sh", DaemonCommand.command())
    }

    @Test
    fun `rejects a blank source directory`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonCommand.script("  ")
        }
    }
}
