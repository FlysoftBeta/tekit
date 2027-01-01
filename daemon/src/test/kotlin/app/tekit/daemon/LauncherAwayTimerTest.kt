package app.tekit.daemon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherAwayTimerTest {
    @Test
    fun cleanupRunsOncePerMinuteAwayFromHome() {
        val timer = LauncherAwayTimer()
        assertFalse(timer.isDue(0, launcherSeen = false, loginVisible = false))
        assertFalse(timer.isDue(59_999, launcherSeen = false, loginVisible = false))
        assertTrue(timer.isDue(60_000, launcherSeen = false, loginVisible = false))
        timer.markAttempted()
        timer.invalidateObservation()
        assertFalse(timer.isDue(60_001, launcherSeen = false, loginVisible = false))
        assertFalse(timer.isDue(120_001, launcherSeen = false, loginVisible = false))
        assertFalse(timer.isDue(121_000, launcherSeen = true, loginVisible = false))
        assertFalse(timer.isDue(122_000, launcherSeen = false, loginVisible = false))
        assertTrue(timer.isDue(182_000, launcherSeen = false, loginVisible = false))
    }

    @Test
    fun visitingHomeResetsPendingCleanupAndVisibleLoginDefersIt() {
        val timer = LauncherAwayTimer()
        assertFalse(timer.isDue(0, launcherSeen = false, loginVisible = false))
        assertFalse(timer.isDue(59_999, launcherSeen = true, loginVisible = false))
        assertFalse(timer.isDue(60_000, launcherSeen = false, loginVisible = false))
        assertFalse(timer.isDue(119_999, launcherSeen = false, loginVisible = false))
        assertFalse(timer.isDue(120_000, launcherSeen = false, loginVisible = true))
        assertTrue(timer.isDue(120_001, launcherSeen = false, loginVisible = false))
    }
}
