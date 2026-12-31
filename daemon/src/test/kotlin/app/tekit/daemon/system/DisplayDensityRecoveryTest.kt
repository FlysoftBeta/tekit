package app.tekit.daemon.system

import app.tekit.protocol.DisplayRecoveryPlan
import app.tekit.protocol.DisplayRecoveryResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class DisplayDensityRecoveryTest {
    @Test
    fun fallsBackToTheCurrentDensityWhenTheInitialDensityIsUnavailable() {
        var density = 440
        DisplayDensity(
            readInitialDensity = { throw RpcException(ErrorCode.UNAVAILABLE, "initial density unavailable") },
            readCurrentDensity = { density },
            writeDensity = { value, clearOverride ->
                assertFalse(clearOverride)
                density = value
            },
        ).use { display ->
            assertEquals(440, display.baseline())
            assertEquals(440, display.tryDensity(480))
            assertEquals(480, density)
        }
        assertEquals(440, density)
    }

    @Test
    fun restoresTheLiveTrialsPreviousDensityInsteadOfTheFallback() {
        val device = Device(density = 440)
        device.owner().use { display ->
            assertEquals(440, display.tryDensity(480))
            assertEquals(440, display.tryDensity(500))

            assertEquals(DisplayRecoveryResult(440, restored = true), display.recover(plan(500)))
            assertEquals(DisplayRecoveryResult(440, restored = false), display.recover(plan(500)))
            assertEquals(listOf(480, 500, 440), device.writes)
        }
    }

    @Test
    fun clearsAnOrphanedOverrideOnlyWhenTheDeviceStillShowsTheTrialDensity() {
        val device = Device(density = 480)
        device.owner().use { display ->
            assertEquals(DisplayRecoveryResult(420, restored = true), display.recover(plan(480)))
            device.density = 450
            assertEquals(DisplayRecoveryResult(450, restored = false), display.recover(plan(480)))
            assertEquals(listOf(420), device.writes)
        }
    }

    @Test
    fun preservesAnUnrelatedLiveTrial() {
        val device = Device(density = 440)
        device.owner().use { display ->
            display.tryDensity(500)

            val failure = assertThrows(RpcException::class.java) { display.recover(plan(480)) }

            assertEquals(ErrorCode.UNAVAILABLE, failure.code)
            assertEquals(500, device.density)
            assertEquals(DisplayRecoveryResult(440, restored = true), display.recover(plan(500)))
        }
    }

    @Test
    fun restoresTheOriginalDensityAfterAnUncertainReplacementAndRetry() {
        val device = Device(density = 440)
        device.owner().use { display ->
            display.tryDensity(480)
            device.lostReplyAt = 500
            assertThrows(RpcException::class.java) { display.tryDensity(500) }
            assertEquals(500, device.density)

            device.refuseWriteAt = 440
            assertThrows(RpcException::class.java) { display.recover(plan(500)) }
            assertEquals(500, device.density)

            device.refuseWriteAt = null
            assertEquals(DisplayRecoveryResult(440, restored = true), display.recover(plan(500)))
        }
    }

    @Test
    fun rejectsInvalidFallbackWithoutChangingTheDevice() {
        val device = Device(density = 480)
        device.owner().use { display ->
            val failure = assertThrows(RpcException::class.java) {
                display.recover(DisplayRecoveryPlan(trialDensity = 480, restoreDensity = 0))
            }
            assertEquals(ErrorCode.BAD_REQUEST, failure.code)
            assertEquals(emptyList<Int>(), device.writes)
        }
    }

    private fun plan(target: Int) = DisplayRecoveryPlan(trialDensity = target, restoreDensity = 420)

    private class Device(var density: Int) {
        val writes = mutableListOf<Int>()
        var lostReplyAt: Int? = null
        var refuseWriteAt: Int? = null

        fun owner() = DisplayDensity(
            readInitialDensity = { 420 },
            readCurrentDensity = { density },
            writeDensity = { value, _ ->
                if (value == refuseWriteAt) throw RpcException(ErrorCode.PERMISSION_DENIED, "write refused")
                writes += value
                density = value
                if (value == lostReplyAt) throw RpcException(ErrorCode.DISCONNECTED, "reply lost")
            },
        )
    }
}
