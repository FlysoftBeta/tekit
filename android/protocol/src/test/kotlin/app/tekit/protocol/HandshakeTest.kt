package app.tekit.protocol

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class HandshakeTest {
    @get:Rule
    val deadline: Timeout = Timeout.seconds(15)

    private val hello = Frame.Hello(Role.SYSTEMD, Endpoints.PROTOCOL_VERSION, 42, 0, "test-token")
    private val ack = Frame.HelloAck(Role.ROOTD, 43, 2000)

    @Test
    fun initiatorAndAcceptorReceiveEachOthersIdentity() {
        TestTransportPair().use { pipes ->
            runBlocking {
                val accepted = async {
                    Handshake.accept(pipes.right, ack, Role.SYSTEMD) { candidate ->
                        assertEquals(hello, candidate)
                        null
                    }
                }

                assertEquals(ack, Handshake.initiate(pipes.left, hello, Role.ROOTD))
                assertEquals(hello, accepted.await())
            }
        }
    }

    @Test
    fun versionMismatchSendsProtocolFailure() {
        assertRejection(hello.copy(protocolVersion = Endpoints.PROTOCOL_VERSION + 1), ErrorCode.PROTOCOL)
    }

    @Test
    fun wrongRoleSendsProtocolFailure() {
        assertRejection(hello.copy(role = Role.MDMSTORE), ErrorCode.PROTOCOL)
    }

    @Test
    fun validationRejectionSendsPermissionDeniedFailure() {
        assertRejection(hello, ErrorCode.PERMISSION_DENIED) {
            RpcError(ErrorCode.PERMISSION_DENIED, "token rejected")
        }
    }

    @Test
    fun silentPeerTimesOut() {
        TestTransportPair().use { pipes ->
            runBlocking {
                assertRpcError(ErrorCode.TIMEOUT) {
                    Handshake.initiate(pipes.left, hello, Role.ROOTD)
                }
            }
        }
    }

    private fun assertRejection(
        candidate: Frame.Hello,
        expectedCode: ErrorCode,
        validate: (Frame.Hello) -> RpcError? = { null },
    ) {
        TestTransportPair().use { pipes ->
            val received = AtomicReference<Frame?>()
            val initiator = object : FrameTransport by pipes.left {
                override fun read(): Frame? = pipes.left.read().also(received::set)
            }

            runBlocking {
                val acceptor = async {
                    assertRpcError(expectedCode) { Handshake.accept(pipes.right, ack, Role.SYSTEMD, validate) }
                }
                val initiatorFailure = assertRpcError(expectedCode) {
                    Handshake.initiate(initiator, candidate, Role.ROOTD)
                }
                val acceptorFailure = acceptor.await()

                assertEquals(Frame.Failure(0, acceptorFailure.toError()), received.get())
                assertEquals(acceptorFailure.toError(), initiatorFailure.toError())
            }
        }
    }
}
