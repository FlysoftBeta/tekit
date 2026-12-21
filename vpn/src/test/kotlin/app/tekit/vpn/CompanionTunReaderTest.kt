package app.tekit.vpn

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class CompanionTunReaderTest {
    @Test
    fun mountsTheReplacementBeforeTheOldReadReturnsAndClosesTheLateLease() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val reader = CompanionTunReader(timeoutMs = TEST_TIMEOUT_MS)
            val sessions = MutableStateFlow<Long?>(1)
            val stale = BlockingRead()
            val replacement = TestLease()
            val mounted = Channel<TestLease>(Channel.UNLIMITED)
            val watcher = launch {
                watchCompanionTun(
                    sessionIds = sessions,
                    onSessionChanged = {},
                    sampleAndApply = { sessionId ->
                        val sample = reader.readTestLease(sessionId) {
                            if (sessionId == 1L) stale.take() else replacement
                        }
                        if (sample is CompanionTunRead.Present) mounted.send(sample.lease)
                    },
                    pollMs = LONG_POLL_MS,
                )
            }
            try {
                stale.started.await()
                sessions.value = 2L
                assertSame(replacement, mounted.receive())
                assertEquals(0, replacement.closeCount.get())

                stale.release()
                stale.lease.closed.await()
                assertEquals(1, stale.lease.closeCount.get())
                assertNull(mounted.tryReceive().getOrNull())
            } finally {
                stale.release()
                watcher.cancelAndJoin()
                replacement.close()
            }
        }
    }

    @Test
    fun detachesOnReplacementAndLossAndReadsEachNewPeerWithoutWaitingForAPoll() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val sessions = MutableSharedFlow<Long?>(replay = 1)
            val events = Channel<String>(Channel.UNLIMITED)
            var mounted: Long? = null
            val watcher = launch {
                watchCompanionTun(
                    sessionIds = sessions,
                    onSessionChanged = {
                        mounted?.let { events.send("detach $it") }
                        mounted = null
                    },
                    sampleAndApply = { id ->
                        mounted = id
                        events.send("mount $id")
                    },
                    pollMs = LONG_POLL_MS,
                )
            }
            try {
                sessions.emit(1L)
                assertEquals("mount 1", events.receive())

                sessions.emit(1L)
                sessions.emit(2L)
                assertEquals("detach 1", events.receive())
                assertEquals("mount 2", events.receive())

                sessions.emit(null)
                assertEquals("detach 2", events.receive())
                sessions.emit(3L)
                assertEquals("mount 3", events.receive())
            } finally {
                watcher.cancelAndJoin()
            }
        }
    }

    @Test
    fun timeoutsKeepReadSlotsUntilTheSynchronousCallsReturn() = runBlocking {
        withTimeout(TEST_TIMEOUT_MS) {
            val reader = CompanionTunReader()
            val first = BlockingRead()
            val second = BlockingRead()
            val unexpectedReads = AtomicInteger()
            suspend fun rejected(sessionId: Long) {
                val result = reader.readTestLease(sessionId) {
                    unexpectedReads.incrementAndGet()
                    null
                }
                assertSame(CompanionTunRead.Unavailable, result)
            }
            try {
                val firstCaller = async { reader.readTestLease(1L, first::take) }
                first.started.await()
                rejected(1L)

                val secondCaller = async { reader.readTestLease(2L, second::take) }
                second.started.await()
                assertSame(CompanionTunRead.Unavailable, firstCaller.await())
                assertSame(CompanionTunRead.Unavailable, secondCaller.await())

                repeat(3) {
                    rejected(1L)
                    rejected(2L)
                    rejected(3L)
                }
                assertEquals(0, unexpectedReads.get())

                first.release()
                first.lease.closed.await()
                assertEquals(1, first.lease.closeCount.get())
                assertSame(CompanionTunRead.Absent, reader.readTestLease(3L) { null })
                rejected(2L)

                second.release()
                second.lease.closed.await()
                assertEquals(1, second.lease.closeCount.get())
                assertEquals(0, unexpectedReads.get())
            } finally {
                first.release()
                second.release()
            }
        }
    }

    private suspend fun CompanionTunReader.readTestLease(
        sessionId: Long,
        take: () -> TestLease?,
    ): CompanionTunRead<TestLease> = read(sessionId, take, TestLease::close) { throw it }

    private class BlockingRead {
        val lease = TestLease()
        val started = CompletableDeferred<Unit>()
        private val release = CountDownLatch(1)

        fun take(): TestLease {
            started.complete(Unit)
            check(release.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            return lease
        }

        fun release() = release.countDown()
    }

    private class TestLease {
        val closeCount = AtomicInteger()
        val closed = CompletableDeferred<Unit>()

        fun close() {
            closeCount.incrementAndGet()
            closed.complete(Unit)
        }
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 10_000L
        const val LONG_POLL_MS = 60_000L
    }
}
