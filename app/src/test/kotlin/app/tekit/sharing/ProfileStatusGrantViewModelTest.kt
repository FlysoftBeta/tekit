package app.tekit.sharing

import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStatusGrantViewModelTest {
    private val verifiedBridge = Proxy.newProxyInstance(
        IPrimaryBridge::class.java.classLoader,
        arrayOf(IPrimaryBridge::class.java),
    ) { _, method, _ -> error("Unexpected bridge method ${method.name}") } as IPrimaryBridge

    @Test
    fun `a replacement observer receives the existing grant result`() = runBlocking {
        val model = ProfileStatusGrantViewModel()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val acceptance = model.accept {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                StatusGrantAcceptance.Accepted
            }
            val originalObserver = async(start = CoroutineStart.UNDISPATCHED) { acceptance.await() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            originalObserver.cancelAndJoin()

            val retainedAcceptance = model.accept { error("Grant acceptance already underway") }
            assertSame(acceptance, retainedAcceptance)
            release.countDown()

            assertEquals(StatusGrantAcceptance.Accepted, withTimeout(5_000) { retainedAcceptance.await() })
        } finally {
            model.cancelAcceptance()
            release.countDown()
        }
    }

    @Test
    fun `cancelling during the persisted grant check discards the grant`() =
        verifyFinalGrantDecision(cancelReceiver = true)

    @Test
    fun `an active receiver keeps the verified persisted grant`() = verifyFinalGrantDecision(cancelReceiver = false)

    @Test
    fun `the final grant check fails at the deadline even after the query returns`() =
        verifyFinalGrantDecision(cancelReceiver = false, expireReceiver = true)

    @Test
    fun `a stalled query expires on the original deadline across rotation`() = verifyStalledQuery(expire = true)

    @Test
    fun `cancellation cleans up a stalled query before a new request`() = verifyStalledQuery(expire = false)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun verifyStalledQuery(expire: Boolean) = runBlocking {
        val model = ProfileStatusGrantViewModel()
        val replacement = ProfileStatusGrantViewModel()
        val queries = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = TestCoroutineScheduler()
        val dispatcher = UnconfinedTestDispatcher(scheduler)
        val remainingMs = 10_000L
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CountDownLatch(1)
        var reservedUri: String? = null
        var persistedUri: String? = null

        suspend fun accept(uri: String, deadlineMs: Long, query: () -> IPrimaryBridge?) = acceptStatusGrant(
            queryScope = queries,
            deadlineMs = deadlineMs,
            nowMs = { DEADLINE - remainingMs + scheduler.currentTime },
            reserve = { stillAccepting ->
                check(stillAccepting())
                assertNull(reservedUri)
                assertNull(persistedUri)
                reservedUri = uri
                persistedUri = uri
                true
            },
            query = query,
            complete = { bridge, stillAccepting ->
                assertEquals("next", uri)
                assertSame(verifiedBridge, bridge)
                assertEquals(uri, reservedUri)
                assertTrue(stillAccepting())
                reservedUri = null
                true
            },
            discard = {
                assertEquals(uri, reservedUri)
                reservedUri = null
                persistedUri = null
            },
        )

        try {
            val acceptance = model.accept {
                withContext(dispatcher) {
                    accept("original", DEADLINE) {
                        queryStarted.complete(Unit)
                        check(releaseQuery.await(5, TimeUnit.SECONDS))
                        verifiedBridge
                    }
                }
            }
            val firstObserver = async(start = CoroutineStart.UNDISPATCHED) { acceptance.await() }
            withTimeout(5_000) { queryStarted.await() }
            val worker = checkNotNull(queries.coroutineContext[Job]).children.single()
            assertEquals("original", persistedUri)
            firstObserver.cancelAndJoin()

            scheduler.advanceTimeBy(remainingMs - 1)
            scheduler.runCurrent()
            val rotatedAcceptance = model.accept { error("The original attempt should be retained") }
            assertSame(acceptance, rotatedAcceptance)
            assertFalse(rotatedAcceptance.isCompleted)
            assertEquals("original", reservedUri)
            assertEquals("original", persistedUri)
            if (expire) {
                scheduler.advanceTimeBy(1)
                scheduler.runCurrent()
                assertEquals(StatusGrantAcceptance.Failed, withTimeout(5_000) { rotatedAcceptance.await() })
            } else {
                model.cancelAcceptance()
                withTimeout(5_000) { rotatedAcceptance.join() }
                assertTrue(rotatedAcceptance.isCancelled)
            }
            assertNull(reservedUri)
            assertNull(persistedUri)
            assertFalse(worker.isCompleted)

            val next = replacement.accept { accept("next", DEADLINE + 10_000) { verifiedBridge } }
            assertEquals(StatusGrantAcceptance.Accepted, withTimeout(5_000) { next.await() })
            releaseQuery.countDown()
            withTimeout(5_000) { worker.join() }
            assertNull(reservedUri)
            assertEquals("next", persistedUri)
        } finally {
            model.cancelAcceptance()
            replacement.cancelAcceptance()
            releaseQuery.countDown()
            queries.cancel()
        }
    }

    private fun verifyFinalGrantDecision(cancelReceiver: Boolean, expireReceiver: Boolean = false) = runBlocking {
        val model = ProfileStatusGrantViewModel()
        val queries = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val nowMs = AtomicLong(DEADLINE - 10_000)
        val uri = "content://10@app.tekit.status-sharing/preferences/10/c9c4806a-0cea-4070-b79f-e7beced9d577"
        val attempt = IncomingStatusApproval(uri)
        var reservation: IncomingStatusApproval? = attempt
        var recordedUri: String? = uri
        var pendingRelease: String? = null
        var persisted = true
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decision = CompletableDeferred<StatusGrantAcceptance>()
        try {
            val acceptance = model.accept {
                acceptStatusGrant(
                    queryScope = queries,
                    deadlineMs = DEADLINE,
                    nowMs = nowMs::get,
                    reserve = { it() },
                    query = { verifiedBridge },
                    complete = { bridge, stillAccepting ->
                        assertSame(verifiedBridge, bridge)
                        val accepted = attempt.tryComplete(
                            current = reservation,
                            recordedUri = recordedUri,
                            verifyGrant = {
                                started.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                                persisted
                            },
                            select = stillAccepting,
                        )
                        if (accepted) reservation = null
                        accepted
                    },
                    discard = {
                        assertSame(attempt, reservation)
                        reservation = null
                        assertTrue(revokeStatusGrant(
                            blockReads = {
                                pendingRelease = recordedUri
                                recordedUri = null
                                true
                            },
                            release = {
                                assertNull(recordedUri)
                                assertEquals(uri, pendingRelease)
                                persisted = false
                            },
                            clearRecord = {
                                pendingRelease = null
                                true
                            },
                        ))
                    },
                ).also { decision.complete(it) }
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            if (cancelReceiver) model.cancelAcceptance()
            if (expireReceiver) nowMs.set(DEADLINE)
            release.countDown()

            val rejected = cancelReceiver || expireReceiver
            val expected = if (rejected) StatusGrantAcceptance.Failed else StatusGrantAcceptance.Accepted
            assertEquals(expected, withTimeout(5_000) { decision.await() })
            withTimeout(5_000) { acceptance.join() }
            assertEquals(cancelReceiver, acceptance.isCancelled)
            assertNull(reservation)
            assertEquals(if (rejected) null else uri, recordedUri)
            assertNull(pendingRelease)
            assertEquals(!rejected, persisted)
        } finally {
            model.cancelAcceptance()
            release.countDown()
            queries.cancel()
        }
    }

    private companion object {
        const val DEADLINE = 150_000L
    }
}
