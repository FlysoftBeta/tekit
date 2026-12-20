package app.tekit.daemon.system

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class DisplayDensityTest {
    @Test
    fun failedReplacementKeepsTheOriginalTimer() {
        val window = TestDisplayDensity()
        DisplayDensity(window).use { display ->
            assertEquals(RESTORE_DENSITY, display.tryDensity(TRIAL_DENSITY))
            window.rejectNextDensity = REPLACEMENT_DENSITY

            val failure = assertThrows(RpcException::class.java) {
                display.tryDensity(REPLACEMENT_DENSITY)
            }

            assertEquals(ErrorCode.PERMISSION_DENIED, failure.code)
            window.awaitWrites(TRIAL_DENSITY, REPLACEMENT_DENSITY, RESTORE_DENSITY)
            assertEquals(RESTORE_DENSITY, window.currentDensity)
        }
    }

    @Test
    fun failedCancelKeepsTheOriginalTimer() {
        val window = TestDisplayDensity()
        DisplayDensity(window).use { display ->
            display.tryDensity(TRIAL_DENSITY)
            window.rejectNextDensity = RESTORE_DENSITY

            val failure = assertThrows(RpcException::class.java) { display.cancel() }

            assertEquals(ErrorCode.PERMISSION_DENIED, failure.code)
            window.awaitWrites(TRIAL_DENSITY, RESTORE_DENSITY, RESTORE_DENSITY)
            assertEquals(RESTORE_DENSITY, window.currentDensity)
        }
    }

    @Test
    fun cancelAndShutdownCanRetryAFailedTimedRestore() {
        val window = TestDisplayDensity()
        DisplayDensity(window).use { display ->
            window.rejectNextDensity = RESTORE_DENSITY
            display.tryDensity(TRIAL_DENSITY)
            window.awaitWrites(TRIAL_DENSITY, RESTORE_DENSITY)
            assertEquals(TRIAL_DENSITY, window.currentDensity)

            window.rejectNextDensity = RESTORE_DENSITY
            val failure = assertThrows(RpcException::class.java) { display.cancel() }
            assertEquals(ErrorCode.PERMISSION_DENIED, failure.code)
            display.close()

            assertEquals(RESTORE_DENSITY, window.currentDensity)
        }
    }

    @Test
    fun baselineUsesTheRestoreDensityWhenInitialDensityIsUnavailable() {
        val window = TestDisplayDensity(initialDensity = 0)
        DisplayDensity(window).use { display ->
            display.tryDensity(TRIAL_DENSITY)

            assertEquals(RESTORE_DENSITY, display.baseline())
        }
    }

    private class TestDisplayDensity(private val initialDensity: Int = 320) : DisplayDensityAccess {
        private val writes = LinkedBlockingQueue<Int>()

        @Volatile
        var rejectNextDensity: Int? = null

        @Volatile
        var currentDensity = RESTORE_DENSITY
            private set

        override fun readBaseDensity() = currentDensity

        override fun readInitialDensity() = initialDensity

        override fun setForcedDensity(density: Int) {
            try {
                if (rejectNextDensity == density) {
                    rejectNextDensity = null
                    throw RpcException(ErrorCode.PERMISSION_DENIED, "test density write rejected")
                }
                currentDensity = density
            } finally {
                writes.add(density)
            }
        }

        override fun clearForcedDensity() {
            setForcedDensity(initialDensity)
        }

        fun awaitWrites(vararg expected: Int) {
            for (density in expected) {
                assertEquals("attempted density write", density, writes.poll(20, TimeUnit.SECONDS))
            }
        }
    }

    private companion object {
        const val RESTORE_DENSITY = 360
        const val TRIAL_DENSITY = 400
        const val REPLACEMENT_DENSITY = 440
    }
}
