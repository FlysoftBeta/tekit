package app.tekit.daemon

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonServerTest {
    @Test
    fun deniesAWaitingMutationWhenTheCallerDetaches() {
        assertDenied(queuedMutation { primary = null })
    }

    @Test
    fun deniesAWaitingMutationWhenTheCallerIsReplacedByAnAttachmentWithTheSameUid() {
        assertDenied(queuedMutation { primary = checkNotNull(primary).copy() })
    }

    @Test
    fun deniesAWaitingMutationWhenTheCallerMatchesBothRoles() {
        assertDenied(queuedMutation { companion = TestCaller(PRIMARY_UID) })
    }

    @Test
    fun dispatchesAWaitingMutationWhenTheSameCallerIsStillAttached() {
        val outcome = queuedMutation {}

        assertEquals(Frame.Response(0, JsonNull), outcome.frame)
        assertEquals(1, outcome.handlerCalls)
    }

    @Test
    fun waitsForTheFirstSessionThenDispatchesAReadWithoutExclusivity() = runBlocking {
        val firstSession = Job()
        var primary: TestCaller? = null
        val method = Methods.SystemStatus.name
        val handlers = handlers().apply { onRaw(method) { JsonNull } }
        val dispatcher = DaemonCallDispatcher(
            handlers, FileHandlers(), { primary }, { null }, firstSession,
        ) { error("a status request took the exclusive gate") }

        val result = async(start = CoroutineStart.UNDISPATCHED) {
            dispatcher.dispatch(PRIMARY_UID, method, "{}", emptyList(), requiresFile = false)
        }
        assertFalse(result.isCompleted)
        primary = TestCaller(PRIMARY_UID)
        firstSession.complete()

        assertEquals(Frame.Response(0, JsonNull), withTimeout(WAIT_MS) { result.await() })
    }

    private fun assertDenied(outcome: DispatchOutcome) {
        assertEquals(ErrorCode.PERMISSION_DENIED, (outcome.frame as Frame.Failure).error.code)
        assertEquals(0, outcome.handlerCalls)
    }

    private fun queuedMutation(updateWhileWaiting: Sessions.() -> Unit): DispatchOutcome = runBlocking {
        val sessions = Sessions(primary = TestCaller(PRIMARY_UID))
        val waitingForGate = CountDownLatch(1)
        val grantGate = CountDownLatch(1)
        val method = Methods.SystemStop.name
        var releases = 0
        var handlerCalls = 0
        val handlers = handlers().apply {
            onRaw(method) {
                assertEquals(0, releases)
                handlerCalls++
                JsonNull
            }
        }
        val dispatcher = DaemonCallDispatcher(
            handlers = handlers,
            fileHandlers = FileHandlers(),
            session = { sessions.primary },
            companionSession = { sessions.companion },
            firstSession = Job().apply { complete() },
        ) { requestedMethod ->
            assertEquals(method, requestedMethod)
            waitingForGate.countDown()
            assertTrue("the test did not grant the gate", grantGate.await(WAIT_MS, TimeUnit.MILLISECONDS))
            AutoCloseable { releases++ }
        }

        val pending = async(Dispatchers.IO) {
            dispatcher.dispatch(PRIMARY_UID, method, "{}", emptyList(), requiresFile = false)
        }
        try {
            assertTrue("the call did not reach the gate", waitingForGate.await(WAIT_MS, TimeUnit.MILLISECONDS))
            sessions.updateWhileWaiting()
        } finally {
            grantGate.countDown()
        }

        val frame = withTimeout(WAIT_MS) { pending.await() }
        assertEquals(1, releases)
        DispatchOutcome(frame, handlerCalls)
    }

    private fun handlers() = Handlers { _, failure -> throw failure }

    private data class TestCaller(override val appUid: Int) : DaemonCaller

    private class Sessions(var primary: TestCaller?, var companion: TestCaller? = null)

    private data class DispatchOutcome(val frame: Frame, val handlerCalls: Int)

    private companion object {
        const val PRIMARY_UID = 1_010_101
        const val WAIT_MS = 5_000L
    }
}
