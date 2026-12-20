package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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
        assertEquals(
            "installed",
            deployWithWakeLock(30_000, isHeld = { true }, release = { releases++ }) { "installed" },
        )
        assertEquals(1, releases)

        val failure = assertThrows(BootstrapFailure::class.java) {
            deployWithWakeLock(30_000, isHeld = { true }, release = { releases++ }) {
                throw BootstrapFailure("installation failed")
            }
        }
        assertEquals("installation failed", failure.message)
        assertEquals(2, releases)
    }

    @Test
    fun abortsAtCheckpointWhenWakeLockIsLost() {
        var held = true
        var releases = 0
        val failure = assertThrows(BootstrapFailure::class.java) {
            deployWithWakeLock(30_000, isHeld = { held }, release = { releases++ }) { requireWakeLock ->
                held = false
                requireWakeLock()
                throw AssertionError("Deployment continued after the checkpoint")
            }
        }
        assertEquals("The deployment WakeLock is no longer held", failure.message)
        assertEquals(1, releases)
    }

    @Test
    fun rejectsSuccessfulDeploymentWhenWakeLockIsLostBeforeReturn() {
        var held = true
        var releases = 0
        val failure = assertThrows(BootstrapFailure::class.java) {
            deployWithWakeLock(30_000, isHeld = { held }, release = { releases++ }) { requireWakeLock ->
                requireWakeLock()
                held = false
                "installed"
            }
        }
        assertEquals("The deployment WakeLock is no longer held", failure.message)
        assertEquals(1, releases)
    }

    @Test
    fun releasesWhenWakeLockStateCannotBeRead() {
        val stateFailure = IllegalStateException("WakeLock state unavailable")
        var releases = 0
        val failure = assertThrows(BootstrapFailure::class.java) {
            deployWithWakeLock(30_000, isHeld = { throw stateFailure }, release = { releases++ }) {
                throw AssertionError("Deployment started without confirming the WakeLock")
            }
        }
        assertTrue(failure.message.orEmpty().contains("Could not confirm the deployment WakeLock is held"))
        assertSame(stateFailure, failure.cause)
        assertEquals(1, releases)
    }

    @Test
    fun releasesAtDeadlineWhenDeploymentIsStillRunning() {
        val releases = AtomicInteger()
        val released = CountDownLatch(1)
        var releasedDuringDeployment = false
        assertThrows(BootstrapFailure::class.java) {
            deployWithWakeLock(1_000, isHeld = { true }, release = {
                releases.incrementAndGet()
                released.countDown()
            }) { requireWakeLock ->
                releasedDuringDeployment = released.await(5, TimeUnit.SECONDS)
                requireWakeLock()
            }
        }
        assertTrue(releasedDuringDeployment)
        assertEquals(1, releases.get())
    }
}
