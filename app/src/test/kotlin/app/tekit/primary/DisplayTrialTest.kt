package app.tekit.primary

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.DisplayState
import app.tekit.state.DisplayTrialState
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DisplayTrialTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun writesTheTrialBeforeDispatchAndSettlesAfterConfirmationOrCancellation() = runBlocking {
        val fixture = Fixture()
        fixture.daemon.applyDensity = { density ->
            assertEquals(fixture.trialRecord(density), fixture.saved)
            440
        }
        val first = fixture.start(480)
        assertEquals(440, first.previousDensity)
        fixture.daemon.confirmDensity = { assertEquals(fixture.trialRecord(480), fixture.saved) }
        assertTrue(fixture.trials.confirm(first))
        assertEquals(DisplayState(420, 480), fixture.saved)

        fixture.daemon.readBaseline = { error("the saved baseline is available") }
        val second = fixture.start(500)
        fixture.daemon.cancelDensity = { assertEquals(fixture.trialRecord(500), fixture.saved) }
        assertTrue(fixture.trials.cancel(second))
        assertEquals(DisplayState(baseDensity = 420), fixture.saved)
    }

    @Test
    fun keepsTheRecordWhenTheApplyMayHaveExecutedAndClearsADefiniteRefusal() = runBlocking {
        val fixture = Fixture()
        val timeout = RpcException(ErrorCode.TIMEOUT, "apply reply lost")
        fixture.daemon.applyDensity = { throw timeout }
        assertSame(timeout, runCatching { fixture.start(480) }.exceptionOrNull())
        assertEquals(fixture.trialRecord(480), fixture.saved)

        val refusal = RpcException(ErrorCode.PERMISSION_DENIED, "apply rejected")
        fixture.daemon.applyDensity = { throw refusal }
        assertSame(refusal, runCatching { fixture.start(500) }.exceptionOrNull())
        assertEquals(DisplayState(baseDensity = 420), fixture.saved)
    }

    @Test
    fun reportsApplyAndCleanupFailuresAndPreservesTheSavedRecord() = runBlocking {
        val fixture = Fixture()
        val refusal = RpcException(ErrorCode.PERMISSION_DENIED, "apply rejected")
        fixture.daemon.applyDensity = {
            temp.newFolder("${AppStateStore.FILE_NAME}.tmp")
            throw refusal
        }
        val failure = runCatching { fixture.start(480) }.exceptionOrNull() as DisplayTrialCleanupException
        assertSame(refusal, failure.startFailure)
        assertTrue(failure.cleanupFailure.message.orEmpty().contains("cannot write app state"))
        assertEquals(fixture.trialRecord(480), fixture.saved)
    }

    @Test
    fun keepsTheRecordWhenConfirmOrCancelFails() = runBlocking {
        val fixture = Fixture()
        val failure = RpcException(ErrorCode.DISCONNECTED, "reply lost")
        fixture.daemon.confirmDensity = { throw failure }
        val first = fixture.start(480)
        assertSame(failure, runCatching { fixture.trials.confirm(first) }.exceptionOrNull())
        assertEquals(fixture.trialRecord(480), fixture.saved)

        fixture.daemon.cancelDensity = { throw failure }
        val second = fixture.start(500)
        assertSame(failure, runCatching { fixture.trials.cancel(second) }.exceptionOrNull())
        assertEquals(fixture.trialRecord(500), fixture.saved)
    }

    @Test
    fun waitsForConfirmationBeforeApplyingAgainAndIgnoresTheStaleCancellation() = runBlocking {
        withTimeout(5_000) {
            val fixture = Fixture()
            val first = fixture.start(480)
            val reply = CompletableDeferred<Unit>()
            fixture.daemon.confirmDensity = { reply.await() }
            val confirmation = async(start = CoroutineStart.UNDISPATCHED) { fixture.trials.confirm(first) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { fixture.start(500) }
            fixture.daemon.cancelDensity = { error("stale cancellation reached the daemon") }
            val staleCancel = async(start = CoroutineStart.UNDISPATCHED) { fixture.trials.cancel(first) }
            assertFalse(second.isCompleted)
            assertEquals(fixture.trialRecord(480), fixture.saved)

            reply.complete(Unit)
            assertTrue(confirmation.await())
            second.await()
            assertFalse(staleCancel.await())
            assertEquals(fixture.trialRecord(500), fixture.saved)
        }
    }

    @Test
    fun dropsALateBaselineAndRejectsApplyingItInAReplacementSession() = runBlocking {
        withTimeout(5_000) {
            val fixture = Fixture()
            val original = fixture.daemon
            val baseline = fixture.baseline()
            val reply = CompletableDeferred<Int>()
            original.readBaseline = { reply.await() }
            val late = async(start = CoroutineStart.UNDISPATCHED) { fixture.trials.baseline(original.generation) }

            fixture.attach()
            reply.complete(420)
            assertNull(late.await())
            val failure = runCatching { fixture.trials.start(baseline, 480) }.exceptionOrNull() as RpcException
            assertEquals(ErrorCode.DISCONNECTED, failure.code)
            assertEquals(DisplayState(), fixture.saved)
        }
    }

    @Test
    fun keepsTheRecordButDoesNotOpenATrialFromALateApplyReply() = runBlocking {
        withTimeout(5_000) {
            val fixture = Fixture()
            val reply = CompletableDeferred<Int>()
            fixture.daemon.applyDensity = { reply.await() }
            val applying = async(start = CoroutineStart.UNDISPATCHED) { runCatching { fixture.start(480) } }
            fixture.attach()
            reply.complete(420)
            val failure = applying.await().exceptionOrNull() as RpcException
            assertEquals(ErrorCode.DISCONNECTED, failure.code)
            assertEquals(fixture.trialRecord(480), fixture.saved)
        }
    }

    @Test
    fun neverSettlesAnOpenTrialThroughAReplacementSession() = runBlocking {
        val fixture = Fixture()
        val oldTrial = fixture.start(480)
        fixture.attach()
        fixture.daemon.cancelDensity = { error("old trial reached the replacement session") }
        val failure = runCatching { fixture.trials.cancel(oldTrial) }.exceptionOrNull() as RpcException
        assertEquals(ErrorCode.DISCONNECTED, failure.code)
        assertEquals(fixture.trialRecord(480), fixture.saved)
    }

    @Test
    fun cancelsAnAcknowledgedTrialWhenTheWindowClosedBeforeTheReply() = runBlocking {
        val fixture = Fixture()
        withTimeout(5_000) {
            val display = fixture.display(this)
            val baseline = fixture.baseline()
            val reply = CompletableDeferred<Int>()
            fixture.daemon.applyDensity = { reply.await() }
            fixture.daemon.cancelDensity = { assertEquals(fixture.trialRecord(480), fixture.saved) }
            val applying = async(start = CoroutineStart.UNDISPATCHED) { display.start(baseline, 480) }

            applying.cancel()
            assertEquals(fixture.trialRecord(480), fixture.saved)
            reply.complete(420)
        }
        assertEquals(DisplayState(baseDensity = 420), fixture.saved)
    }

    @Test
    fun cancelsAnAcknowledgedTrialWhenTheWindowClosesBeforeReceivingIt() = runBlocking {
        val fixture = Fixture()
        withTimeout(5_000) {
            val display = fixture.display(this)
            val baseline = fixture.baseline()
            val reply = CompletableDeferred<Int>()
            fixture.daemon.applyDensity = { reply.await() }
            val window = WindowDispatcher()
            val applying = async(window, start = CoroutineStart.UNDISPATCHED) { display.start(baseline, 480) }

            reply.complete(420)
            applying.cancel()
            window.deliver()
        }
        assertEquals(DisplayState(baseDensity = 420), fixture.saved)
    }

    @Test
    fun keepsAnUncertainApplyWhenTheWindowHasClosed() = runBlocking {
        val fixture = Fixture()
        withTimeout(5_000) {
            val display = fixture.display(this)
            val baseline = fixture.baseline()
            val reply = CompletableDeferred<Int>()
            fixture.daemon.applyDensity = { reply.await() }
            fixture.daemon.cancelDensity = { error("cancel sent before apply was acknowledged") }
            val applying = async(start = CoroutineStart.UNDISPATCHED) { runCatching { display.start(baseline, 480) } }

            applying.cancel()
            reply.completeExceptionally(RpcException(ErrorCode.TIMEOUT, "apply reply lost"))
        }
        assertEquals(fixture.trialRecord(480), fixture.saved)
    }

    @Test
    fun keepsTheRecordIfAnAbandonedTrialCannotBeCancelled() = runBlocking {
        val fixture = Fixture()
        withTimeout(5_000) {
            val failed = CompletableDeferred<Exception>()
            val display = fixture.display(this) { failed.complete(it) }
            val baseline = fixture.baseline()
            val reply = CompletableDeferred<Int>()
            val failure = RpcException(ErrorCode.DISCONNECTED, "cancel reply lost")
            fixture.daemon.applyDensity = { reply.await() }
            fixture.daemon.cancelDensity = { throw failure }
            val applying = async(start = CoroutineStart.UNDISPATCHED) { display.start(baseline, 480) }

            applying.cancel()
            reply.complete(420)
            assertSame(failure, failed.await())
        }
        assertEquals(fixture.trialRecord(480), fixture.saved)
    }

    @Test
    fun lateWindowCleanupDoesNotCancelANewerTrial() = runBlocking {
        val fixture = Fixture()
        withTimeout(5_000) {
            val display = fixture.display(this)
            val baseline = fixture.baseline()
            val reply = CompletableDeferred<Int>()
            fixture.daemon.applyDensity = { reply.await() }
            fixture.daemon.cancelDensity = { error("old window cancelled the newer trial") }
            val window = WindowDispatcher()
            val applying = async(window, start = CoroutineStart.UNDISPATCHED) { display.start(baseline, 480) }

            reply.complete(420)
            applying.cancel()
            display.start(baseline, 500)
            window.deliver()
        }
        assertEquals(fixture.trialRecord(500), fixture.saved)
    }

    private class WindowDispatcher : CoroutineDispatcher() {
        private val pending = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pending.addLast(block)
        }

        fun deliver() = pending.removeFirst().run()
    }

    private inner class Fixture {
        private val store = AppStateStore(temp.root.resolve(AppStateStore.FILE_NAME))
        private val startTime = 1_000L
        private var nextGeneration = 0L
        var daemon = Session(++nextGeneration)
            private set

        val saved: DisplayState get() = store.loadOrSeed(AppState()).state.display
        val trials = DisplayTrials(
            readySession = { daemon },
            readDisplay = { saved },
            updateDisplay = { update -> store.update { it.copy(display = update(it.display)) } },
            now = { startTime },
        )

        init {
            store.loadOrSeed(AppState())
        }

        fun attach() {
            daemon = Session(++nextGeneration)
        }

        suspend fun baseline(): DisplayBaseline = checkNotNull(trials.baseline(daemon.generation))

        suspend fun start(density: Int): AppliedDisplayTrial = trials.start(baseline(), density)

        fun trialRecord(density: Int): DisplayState =
            DisplayState(420, density, DisplayTrialState(density, startTime))

        fun display(
            scope: CoroutineScope,
            reportCancelFailure: (Exception) -> Unit = { throw it },
        ): PrimaryDisplay = PrimaryDisplay(scope, trials, Dispatchers.Unconfined, reportCancelFailure)

        inner class Session(override val generation: Long) : DisplayTrialSession {
            var readBaseline: suspend () -> Int = { 420 }
            var applyDensity: suspend (Int) -> Int = { 420 }
            var confirmDensity: suspend () -> Unit = {}
            var cancelDensity: suspend () -> Unit = {}

            override fun isCurrent(): Boolean = this === daemon
            override suspend fun measureBaseline(): Int = readBaseline()
            override suspend fun tryDensity(targetDensity: Int): Int = applyDensity(targetDensity)

            override suspend fun confirm() {
                requireAttached()
                confirmDensity()
            }

            override suspend fun cancel() {
                requireAttached()
                cancelDensity()
            }

            private fun requireAttached() {
                if (!isCurrent()) throw RpcException(ErrorCode.DISCONNECTED, "detached")
            }
        }
    }
}
