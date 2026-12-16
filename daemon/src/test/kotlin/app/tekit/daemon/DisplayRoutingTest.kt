package app.tekit.daemon

import app.tekit.daemon.system.DisplayControl
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DisplayRoutingTest {
    @Test
    fun displayScopeSelectsTargetForTheMainUserAndMainForOtherUsers() {
        assertEquals(DisplayScope.TARGET, displayScope(Endpoints.USER_ID))
        for (target in listOf(10, 11, Endpoints.MAX_USER_ID)) {
            assertEquals("target $target", DisplayScope.MAIN, displayScope(target))
        }
    }

    @Test
    fun mainTargetRoutesEveryDensityOperationToTheTargetDisplay() {
        val target = RecordingDisplay(measuredBaseline = 300)
        val main = RecordingDisplay(measuredBaseline = 420)
        var recorded: Int? = null
        val recordedValues = mutableListOf<Int>()
        val router = DisplayRouter(
            target = target,
            main = main,
            targetUserId = Endpoints.USER_ID,
            recordedBaseline = { recorded },
            recordBaseline = {
                recorded = it
                recordedValues += it
            },
        )

        assertSame(target, router.display)
        assertEquals(300, router.baseline(true))
        assertEquals(320, router.tryDensity(320))
        router.confirm()
        router.cancel()

        assertEquals(1, target.baselineCalls)
        assertEquals(listOf(320), target.tryDensities)
        assertEquals(1, target.confirmCalls)
        assertEquals(1, target.cancelCalls)
        assertEquals(listOf(300), recordedValues)
        assertEquals(0, main.baselineCalls)
        assertTrue(main.tryDensities.isEmpty())
        assertEquals(0, main.confirmCalls)
        assertEquals(0, main.cancelCalls)
    }

    @Test
    fun managedTargetRoutesEveryDensityOperationToTheMainDisplay() {
        val target = RecordingDisplay(measuredBaseline = 300)
        val main = RecordingDisplay(measuredBaseline = 420)
        var recorded: Int? = null
        val recordedValues = mutableListOf<Int>()
        val router = DisplayRouter(
            target = target,
            main = main,
            targetUserId = 10,
            recordedBaseline = { recorded },
            recordBaseline = {
                recorded = it
                recordedValues += it
            },
        )

        assertSame(main, router.display)
        assertEquals(420, router.baseline(true))
        assertEquals(320, router.tryDensity(320))
        router.confirm()
        router.cancel()

        assertEquals(1, main.baselineCalls)
        assertEquals(listOf(320), main.tryDensities)
        assertEquals(1, main.confirmCalls)
        assertEquals(1, main.cancelCalls)
        assertEquals(listOf(420), recordedValues)
        assertEquals(0, target.baselineCalls)
        assertTrue(target.tryDensities.isEmpty())
        assertEquals(0, target.confirmCalls)
        assertEquals(0, target.cancelCalls)
    }

    @Test
    fun recordedBaselineIsReturnedWithoutMeasuring() {
        for (targetUserId in listOf(Endpoints.USER_ID, 10)) {
            val target = RecordingDisplay(measuredBaseline = 300)
            val main = RecordingDisplay(measuredBaseline = 420)
            val router = DisplayRouter(
                target = target,
                main = main,
                targetUserId = targetUserId,
                recordedBaseline = { 480 },
                recordBaseline = { fail("recorded baseline must not be replaced") },
            )

            assertEquals(targetUserId.toString(), 480, router.baseline(false))
            assertEquals(targetUserId.toString(), 480, router.baseline(true))
            assertEquals(0, target.baselineCalls)
            assertEquals(0, main.baselineCalls)
        }
    }

    @Test
    fun missingBaselineWithoutMeasurementIsNotFound() {
        for (targetUserId in listOf(Endpoints.USER_ID, 10)) {
            val target = RecordingDisplay()
            val main = RecordingDisplay()
            val router = DisplayRouter(
                target = target,
                main = main,
                targetUserId = targetUserId,
                recordedBaseline = { null },
                recordBaseline = { fail("nothing is measured without a measurement request") },
            )

            try {
                router.baseline(false)
                fail("target $targetUserId should report the missing baseline")
            } catch (failure: RpcException) {
                assertEquals(ErrorCode.NOT_FOUND, failure.code)
                assertEquals("the display baseline has not been measured", failure.message)
            }
            assertEquals(0, target.baselineCalls)
            assertEquals(0, main.baselineCalls)
        }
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
