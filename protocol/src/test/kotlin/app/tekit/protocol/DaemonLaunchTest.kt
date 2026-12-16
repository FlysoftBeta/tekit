package app.tekit.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DaemonLaunchTest {
    @Test
    fun `builds the direct start command with a non-zero user id`() {
        assertEquals(
            "/system/bin/env CLASSPATH=/data/app/~~abc==/app.tekit-xyz==/base.apk " +
                "/system/bin/app_process /system/bin --nice-name=tekit-daemon " +
                "app.tekit.daemon.DaemonMain boot 10",
            DaemonLaunch.command("/data/app/~~abc==/app.tekit-xyz==/base.apk", 10),
        )
    }

    @Test
    fun `builds the direct start command for user zero`() {
        assertEquals(
            "/system/bin/env CLASSPATH=/data/app/~~abc==/app.tekit-xyz==/base.apk " +
                "/system/bin/app_process /system/bin --nice-name=tekit-daemon " +
                "app.tekit.daemon.DaemonMain boot 0",
            DaemonLaunch.command("/data/app/~~abc==/app.tekit-xyz==/base.apk", 0),
        )
    }

    @Test
    fun `rejects a blank source directory`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonLaunch.command("  ", 0)
        }
    }

    @Test
    fun `rejects a source directory with whitespace`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonLaunch.command("/data/app/a b/base.apk", 0)
        }
    }

    @Test
    fun `rejects a user id below the range`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonLaunch.command("/data/app/base.apk", -1)
        }
    }

    @Test
    fun `rejects a user id above the range`() {
        assertThrows(IllegalArgumentException::class.java) {
            DaemonLaunch.command("/data/app/base.apk", 100_000)
        }
    }

    @Test
    fun `shares the log buffer path`() {
        assertEquals("/sdcard/tekit/logbuffer", DaemonLaunch.LOG_BUFFER_PATH)
    }
}
