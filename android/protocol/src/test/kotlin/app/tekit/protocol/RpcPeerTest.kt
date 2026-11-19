package app.tekit.protocol

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RpcPeerTest {
    @Test
    fun bothPeersCanCallConcurrently() = runBlocking {
        val leftStarted = CompletableDeferred<Unit>()
        val rightStarted = CompletableDeferred<Unit>()
        val leftIdentity = PingResult(Role.ENG, 42, 0, 100, "u:r:su:s0")
        val rightIdentity = PingResult(Role.ADB, 43, 2000, 200, "u:r:shell:s0")
        val leftHandlers = Handlers().apply {
            on(Methods.Ping) {
                leftStarted.complete(Unit)
                rightStarted.await()
                leftIdentity
            }
        }
        val rightHandlers = Handlers().apply {
            on(Methods.Ping) {
                rightStarted.complete(Unit)
                leftStarted.await()
                rightIdentity
            }
        }

        withPeers(leftHandlers, rightHandlers) { left, right ->
            val fromLeft = async { left.call(Methods.Ping, Unit) }
            val fromRight = async { right.call(Methods.Ping, Unit) }

            assertEquals(rightIdentity, fromLeft.await())
            assertEquals(leftIdentity, fromRight.await())
        }
    }

    @Test
    fun deliversEventsInOrder() = runBlocking {
        val eventType = EventType("test.sequence", Int.serializer())
        val events = Channel<Frame.Event>(Channel.UNLIMITED)
        val sequence = listOf(3, 1, 2)

        withPeers(onRightEvent = { check(events.trySend(it).isSuccess) }) { left, _ ->
            sequence.forEach { left.emit(eventType, it) }

            assertEquals(
                sequence.map { Frame.Event(eventType.name, JsonPrimitive(it)) },
                List(sequence.size) { events.receive() },
            )
        }
    }

    @Test
    fun unansweredCallTimesOut() = runBlocking {
        val handlerStarted = CompletableDeferred<Unit>()

        withPeers(rightHandlers = nonRespondingHandler(handlerStarted)) { left, _ ->
            assertRpcError(ErrorCode.TIMEOUT) { left.call(Methods.Ping, Unit, 500.milliseconds) }
            handlerStarted.await()
        }
    }

    @Test
    fun closingRemotePeerFailsInFlightCallAndClosesBothPeers() = runBlocking {
        val handlerStarted = CompletableDeferred<Unit>()

        withPeers(rightHandlers = nonRespondingHandler(handlerStarted)) { left, right ->
            val inFlight = async {
                assertRpcError(ErrorCode.DISCONNECTED) { left.call(Methods.Ping, Unit) }
            }
            handlerStarted.await()
            right.close()

            inFlight.await()
            assertEquals(ErrorCode.DISCONNECTED, right.closed.await().code)
            assertEquals(ErrorCode.DISCONNECTED, left.closed.await().code)
        }
    }

    @Test
    fun callAfterCloseFailsWithoutWaitingForReply() = runBlocking {
        withPeers { left, _ ->
            left.close()

            assertRpcError(ErrorCode.DISCONNECTED) { left.call(Methods.Ping, Unit, Duration.ZERO) }
        }
    }

    @Test
    fun helloAfterHandshakeClosesLinkWithProtocolError() = runBlocking {
        withTimeout(5.seconds) {
            TestTransportPair().use { pipes ->
                val hello = Frame.Hello(Role.ENG, Endpoints.PROTOCOL_VERSION, 42, 0, null)
                val ack = Frame.HelloAck(Role.ADB, 43, 2000)
                val accepted = async { Handshake.accept(pipes.right, ack, Role.ENG) { null } }
                Handshake.initiate(pipes.left, hello, Role.ADB)
                accepted.await()

                val peer = RpcPeer("right", pipes.right, Handlers(), {}, this)
                try {
                    peer.start()
                    pipes.left.write(hello)

                    assertEquals(ErrorCode.PROTOCOL, peer.closed.await().code)
                    assertRpcError(ErrorCode.DISCONNECTED) { peer.call(Methods.Ping, Unit, Duration.ZERO) }
                    assertNull(runInterruptible(Dispatchers.IO) { pipes.left.read() })
                } finally {
                    peer.close()
                }
            }
        }
    }

    private fun nonRespondingHandler(started: CompletableDeferred<Unit>): Handlers = Handlers().apply {
        on(Methods.Ping) {
            started.complete(Unit)
            awaitCancellation()
        }
    }

    private suspend fun withPeers(
        leftHandlers: Handlers = Handlers(),
        rightHandlers: Handlers = Handlers(),
        onRightEvent: (Frame.Event) -> Unit = {},
        block: suspend CoroutineScope.(RpcPeer, RpcPeer) -> Unit,
    ) = withTimeout(5.seconds) {
        TestTransportPair().use { pipes ->
            val left = RpcPeer("left", pipes.left, leftHandlers, {}, this)
            val right = RpcPeer("right", pipes.right, rightHandlers, onRightEvent, this)
            try {
                left.start()
                right.start()
                block(left, right)
            } finally {
                left.close()
                right.close()
            }
        }
    }
}
