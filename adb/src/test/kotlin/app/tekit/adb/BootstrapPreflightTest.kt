package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BootstrapPreflightTest {
    @Test
    fun requiresMainUserInForegroundWithUnlockedStorageAndDismissedKeyguard() {
        assertThrows(BootstrapFailure::class.java) {
            verifyMainUserUnlocked(10, { true }, { false })
        }
        assertThrows(BootstrapFailure::class.java) {
            verifyMainUserUnlocked(0, { false }, { false })
        }
        assertThrows(BootstrapFailure::class.java) {
            verifyMainUserUnlocked(0, { true }, { true })
        }
        verifyMainUserUnlocked(0, { true }, { false })
    }

    @Test
    fun releasesOnSuccessAndPropagatesDeploymentFailure() {
        var releases = 0
        assertEquals("installed", deployWithWakeLock(30_000, { releases++ }) { "installed" })
        assertEquals(1, releases)

        val failure = assertThrows(BootstrapFailure::class.java) {
            deployWithWakeLock(30_000, { releases++ }) {
                throw BootstrapFailure("installation failed")
            }
        }
        assertEquals("installation failed", failure.message)
        assertEquals(2, releases)
    }

    @Test
    fun releasesAtDeadlineWhenDeploymentIsStillRunning() {
        val releases = AtomicInteger()
        val released = CountDownLatch(1)
        assertThrows(BootstrapFailure::class.java) {
            deployWithWakeLock(10, release = {
                releases.incrementAndGet()
                released.countDown()
            }) { requireWakeLock ->
                assertTrue(released.await(5, TimeUnit.SECONDS))
                requireWakeLock()
            }
        }
        assertEquals(1, releases.get())
    }
}
