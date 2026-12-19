package app.tekit.ipc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonVersionCheckTest {
    @Test
    fun matchingBuildVersionsAreAccepted() {
        assertTrue(DaemonVersionCheck.matches(daemonVersionCode = 55, appVersionCode = 55))
    }

    @Test
    fun onlyTheSamePositiveBuildVersionIsAccepted() {
        assertFalse(DaemonVersionCheck.matches(daemonVersionCode = 54, appVersionCode = 55))
        assertFalse(DaemonVersionCheck.matches(daemonVersionCode = 56, appVersionCode = 55))
        assertFalse(DaemonVersionCheck.matches(daemonVersionCode = 0, appVersionCode = 55))
    }
}
