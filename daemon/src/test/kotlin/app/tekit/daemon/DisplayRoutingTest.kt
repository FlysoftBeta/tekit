package app.tekit.daemon

import app.tekit.daemon.system.DisplayControl
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class DisplayRoutingTest {
    @Test
    fun everyDensityOperationDrivesTheMainDisplay() {
        val main = RecordingDisplay(measuredBaseline = 420)
        var recorded: Int? = null
        val recordedValues = mutableListOf<Int>()
        val router = DisplayRouter(
            display = main,
            recordedBaseline = { recorded },
            recordBaseline = {
                recorded = it
                recordedValues += it
            },
        )

        assertEquals(420, router.baseline(true))
        assertEquals(320, router.tryDensity(320))
        router.confirm()
        router.cancel()

        assertEquals(1, main.baselineCalls)
        assertEquals(listOf(320), main.tryDensities)
        assertEquals(1, main.confirmCalls)
        assertEquals(1, main.cancelCalls)
        assertEquals(listOf(420), recordedValues)
    }

    @Test
    fun recordedBaselineIsReturnedWithoutMeasuring() {
        val main = RecordingDisplay(measuredBaseline = 420)
        val router = DisplayRouter(
            display = main,
            recordedBaseline = { 480 },
            recordBaseline = { fail("recorded baseline must not be replaced") },
        )

        assertEquals(480, router.baseline(false))
        assertEquals(480, router.baseline(true))
        assertEquals(0, main.baselineCalls)
    }

    @Test
    fun missingBaselineWithoutMeasurementIsNotFound() {
        val main = RecordingDisplay()
        val router = DisplayRouter(
            display = main,
            recordedBaseline = { null },
            recordBaseline = { fail("nothing is measured without a measurement request") },
        )

        try {
            router.baseline(false)
            fail("the missing baseline should be reported")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.NOT_FOUND, failure.code)
            assertEquals("the display baseline has not been measured", failure.message)
        }
        assertEquals(0, main.baselineCalls)
    }

    private class RecordingDisplay(
        var measuredBaseline: Int = 400,
        var tryResult: Int = 320,
    ) : DisplayControl {
        var baselineCalls = 0
        val tryDensities = mutableListOf<Int>()
        var confirmCalls = 0
        var cancelCalls = 0

        override fun baseline(): Int {
            baselineCalls += 1
            return measuredBaseline
        }

        override fun tryDensity(density: Int): Int {
            tryDensities += density
            return tryResult
        }

        override fun confirm() {
            confirmCalls += 1
        }

        override fun cancel() {
            cancelCalls += 1
        }
    }
}
