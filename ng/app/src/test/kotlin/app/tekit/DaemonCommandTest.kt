package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Test

class DaemonCommandTest {
    @Test
    fun `builds the boot command from the installed APK`() {
        assertEquals(
            "CLASSPATH='/data/app/~~abc==/app.tekit-xyz==/base.apk' " +
                "/system/bin/app_process /system/bin --nice-name=tekit-daemon " +
                "app.tekit.daemon.DaemonMain boot",
            DaemonCommand.command("/data/app/~~abc==/app.tekit-xyz==/base.apk"),
        )
    }

    @Test
    fun `escapes a single quote in the source directory`() {
        assertEquals(
            "CLASSPATH='/data/app/a'\\''b/base.apk' " +
                "/system/bin/app_process /system/bin --nice-name=tekit-daemon " +
                "app.tekit.daemon.DaemonMain boot",
            DaemonCommand.command("/data/app/a'b/base.apk"),
        )
    }
}
