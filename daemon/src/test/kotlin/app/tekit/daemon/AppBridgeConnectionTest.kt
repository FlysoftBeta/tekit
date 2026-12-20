package app.tekit.daemon

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBridgeConnectionTest {
    @Test
    fun aReplyFromAnOutstandingAttachIsReleasedAfterStop() = runBlocking {
        val attaching = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Any>()
        val attachment = Any()
        val released = mutableListOf<Any>()

        coroutineScope {
            val bridge = AppBridgeConnection<Any>(
                scope = this,
                publishSession = { error("a stopped bridge published a session") },
                withdrawSession = { error("a rejected session was never published") },
                release = { released += it },
            )
            bridge.start {
                attaching.complete(Unit)
                withContext(NonCancellable) {
                    val next = withTimeout(5_000L) { reply.await() }
                    assertFalse(bridge.publish(next))
                }
            }

            withTimeout(5_000L) { attaching.await() }
            bridge.stop()
            reply.complete(attachment)
            bridge.start { error("a stopped bridge started again") }
        }

        assertEquals(listOf(attachment), released)
    }

    @Test
    fun stoppingAnAttachedBridgeWithdrawsAndReleasesExactlyOnce() = runBlocking {
        val attached = CompletableDeferred<Unit>()
        val attachment = Any()
        var session: Any? = null
        var withdrawals = 0
        val released = mutableListOf<Any>()

        coroutineScope {
            val bridge = AppBridgeConnection<Any>(
                scope = this,
                publishSession = { session = it },
                withdrawSession = {
                    session = null
                    withdrawals++
                },
                release = { released += it },
            )
            bridge.start {
                assertTrue(bridge.publish(attachment))
                try {
                    attached.complete(Unit)
                    awaitCancellation()
                } finally {
                    bridge.detach(attachment)
                }
            }

            withTimeout(5_000L) { attached.await() }
            assertSame(attachment, session)
            bridge.stop()
            assertNull(session)
            bridge.stop()
        }

        assertEquals(1, withdrawals)
        assertEquals(listOf(attachment), released)
    }

    @Test
    fun aFailedPublicationWithdrawsPartialSessionAndReleasesAttachment() = runBlocking {
        val attachment = Any()
        val failed = IllegalStateException("failed after writing the session")
        var session: Any? = null
        val released = mutableListOf<Any>()

        coroutineScope {
            val bridge = AppBridgeConnection<Any>(
                scope = this,
                publishSession = {
                    session = it
                    throw failed
                },
                withdrawSession = { session = null },
                release = { released += it },
            )
            bridge.start {
                val failure = runCatching { bridge.publish(attachment) }.exceptionOrNull()
                assertSame(failed, failure)
            }
        }

        assertNull(session)
        assertEquals(listOf(attachment), released)
    }
}
