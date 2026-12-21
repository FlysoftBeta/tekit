package app.tekit.adb

import app.tekit.protocol.Endpoints
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryDaemonObservationTest {
    private val userId = 10
    private val field = Endpoints.PRIMARY_DAEMON_READY_USER
    private val observation = PrimaryDaemonObservation(userId)

    @Test
    fun acceptsOnlyAnExactReplyForTheSelectedUser() {
        requireDaemonSessionReady(setOf(field), userId) { userId }
        for (reply in listOf(
            emptyMap(),
            mapOf("unknown" to userId),
            mapOf(field to userId, "unknown" to true),
            mapOf(field to null),
            mapOf(field to userId.toString()),
            mapOf(field to userId.toLong()),
            mapOf(field to userId + 1),
        )) {
            assertThrows(BootstrapFailure::class.java) {
                requireDaemonSessionReady(reply.keys, userId, reply::get)
            }
        }
    }

    @Test
    fun retriesUntilTheSessionIsReady() {
        var replies = 0
        val ready = observation.awaitReady(5_000, ::elapsedRealtime) { ++replies == 2 }
        assertTrue(ready)
    }

    @Test
    fun rejectsAReadyReplyAtTheDeadline() {
        val clock = AtomicLong()
        val ready = observation.awaitReady(5_000, clock::get) {
            clock.set(5_000)
            true
        }
        assertFalse(ready)
    }

    @Test(timeout = 5_000)
    fun observationExpiresWhileAProviderCallIsBlocked() {
        val queryStarted = AtomicBoolean()
        val response = CompletableFuture<Boolean>()
        try {
            assertFalse(observation.awaitReady(500, ::elapsedRealtime) {
                queryStarted.set(true)
                response.join()
            })
            assertTrue(queryStarted.get())
        } finally {
            response.complete(true)
        }
    }

    private fun elapsedRealtime(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
}
