package app.tekit.adb

import app.tekit.protocol.DaemonLaunch
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Test

class ManagedDaemonCommandTest {
    private val managedSourceDir = "/data/app/~~managed==/app.tekit-abc==/base.apk"

    @Test
    fun launchesTheProtocolCommandForTheManagedUser() {
        assertEquals(
            "/system/bin/env CLASSPATH=$managedSourceDir " +
                "/system/bin/app_process /system/bin --nice-name=tekit-daemon " +
                "app.tekit.daemon.DaemonMain boot 10",
            DaemonLaunch.command(managedSourceDir, 10),
        )
    }

    @Test
    fun keepsTheManagedProfileMarkerKeyStable() {
        assertEquals("tekit_managed_profile_user", Endpoints.MANAGED_PROFILE_USER_KEY)
    }
}
