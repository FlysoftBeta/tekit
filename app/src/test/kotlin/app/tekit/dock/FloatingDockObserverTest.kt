package app.tekit.dock

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FloatingDockObserverTest {
    @Test
    fun transientRegistrationFailureRetriesAfterDelay() = runTest {
        val failure = IllegalStateException("Android service unavailable")
        val failures = mutableListOf<RuntimeException>()
        var attempts = 0
        val registration = launch {
            registerFloatingDockObserver(
                register = { if (++attempts == 1) throw failure },
                onFailure = { failures.add(it) },
            )
        }

        runCurrent()
        assertEquals(1, attempts)
        assertEquals(listOf(failure), failures)
        advanceTimeBy(4_999)
        assertEquals(1, attempts)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, attempts)
        assertTrue(registration.isCompleted)
    }

    @Test
    fun cancellingDuringDelayStopsRegistrationRetries() = runTest {
        var attempts = 0
        val registration = launch {
            registerFloatingDockObserver(
                register = {
                    attempts++
                    throw IllegalStateException("Android service unavailable")
                },
                onFailure = {},
            )
        }

        runCurrent()
        registration.cancelAndJoin()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(1, attempts)
    }

    @Test
    fun registrationCancellationPropagatesWithoutRetry() = runTest {
        val registration = launch {
            registerFloatingDockObserver(
                register = { throw CancellationException() },
                onFailure = { throw AssertionError("Cancellation should propagate", it) },
            )
        }

        registration.join()

        assertTrue(registration.isCancelled)
    }
}
