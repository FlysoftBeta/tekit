package app.tekit.daemon

import app.tekit.daemon.system.DisplayControl
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayRoutingTest {
    @Test
    fun everyDensityOperationDrivesTheMainDisplay() {
        val main = RecordingDisplay { 420 }
        val router = DisplayRouter(main)

        assertEquals(420, router.baseline(true))
        assertEquals(400, router.tryDensity(320))
        router.confirm()
        router.cancel()

        assertEquals(1, main.baselineCalls.get())
        assertEquals(listOf(320), main.tryDensities)
        assertEquals(1, main.confirmCalls)
        assertEquals(1, main.cancelCalls)
    }

    @Test
    fun recordedBaselineIsReturnedWithoutMeasuring() {
        val main = RecordingDisplay { 480 }
        val router = DisplayRouter(main)

        assertEquals(480, router.baseline(true))
        assertEquals(480, router.baseline(false))
        assertEquals(480, router.baseline(true))
        assertEquals(1, main.baselineCalls.get())
    }

    @Test
    fun missingBaselineWithoutMeasurementIsNotFound() {
        val main = RecordingDisplay()
        val router = DisplayRouter(main)

        val failure = assertThrows(RpcException::class.java) {
            router.baseline(false)
        }
        assertEquals(ErrorCode.NOT_FOUND, failure.code)
        assertEquals("the display baseline has not been measured", failure.message)
        assertEquals(0, main.baselineCalls.get())
    }

    @Test
    fun concurrentMeasurementRequestsShareTheFirstBaseline() {
        val measuring = CountDownLatch(1)
        val finishMeasurement = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val main = RecordingDisplay { attempt ->
            if (attempt == 1) {
                measuring.countDown()
                assertTrue(finishMeasurement.await(5, TimeUnit.SECONDS))
                420
            } else {
                640
            }
        }
        val router = DisplayRouter(main)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<Int> { router.baseline(true) }
            assertTrue(measuring.await(5, TimeUnit.SECONDS))

            val second = executor.submit<Int> {
                secondStarted.countDown()
                router.baseline(true)
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { second.get(100, TimeUnit.MILLISECONDS) }

            finishMeasurement.countDown()
            assertEquals(420, first.get(5, TimeUnit.SECONDS))
            assertEquals(420, second.get(5, TimeUnit.SECONDS))
            assertEquals(420, router.baseline(false))
            assertEquals(1, main.baselineCalls.get())
        } finally {
            finishMeasurement.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun failedMeasurementLeavesTheBaselineAvailableForRetry() {
        val unavailable = RpcException(ErrorCode.UNAVAILABLE, "window manager unavailable")
        val main = RecordingDisplay { attempt ->
            if (attempt == 1) throw unavailable
            420
        }
        val router = DisplayRouter(main)

        val failure = assertThrows(RpcException::class.java) { router.baseline(true) }
        assertSame(unavailable, failure)
        val missing = assertThrows(RpcException::class.java) { router.baseline(false) }
        assertEquals(ErrorCode.NOT_FOUND, missing.code)

        assertEquals(420, router.baseline(true))
        assertEquals(420, router.baseline(false))
        assertEquals(2, main.baselineCalls.get())
    }

    private class RecordingDisplay(
        private val measure: (Int) -> Int = { 400 },
    ) : DisplayControl {
        val baselineCalls = AtomicInteger()
        val tryDensities = mutableListOf<Int>()
        var confirmCalls = 0
        var cancelCalls = 0

        override fun baseline(): Int = measure(baselineCalls.incrementAndGet())

        override fun tryDensity(density: Int): Int {
            tryDensities += density
            return 400
        }

        override fun confirm() {
            confirmCalls += 1
        }

        override fun cancel() {
            cancelCalls += 1
        }
    }
}
