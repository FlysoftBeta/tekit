package app.tekit.daemon

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Test

class AppBridgeReplyTest {
    @Test
    fun `a reply for the target user is accepted`() {
        assertEquals(10, bridgeSessionUserId(10, 10))
        assertEquals(Endpoints.USER_ID, bridgeSessionUserId(Endpoints.USER_ID, Endpoints.USER_ID))
    }

    @Test
    fun `a reply without a user is rejected`() {
        assertProtocol { bridgeSessionUserId(null, Endpoints.USER_ID) }
        assertProtocol { bridgeSessionUserId(null, 10) }
    }

    @Test
    fun `a reply from another user is rejected`() {
        assertProtocol { bridgeSessionUserId(0, 10) }
        assertProtocol { bridgeSessionUserId(10, Endpoints.USER_ID) }
        assertProtocol { bridgeSessionUserId(11, 10) }
    }

    @Test
    fun `a reply from the same build is accepted`() {
        val code = DaemonVersion.code
        assertEquals(code, bridgeSessionVersionCode(DaemonVersion.productVersion, code))
    }

    @Test
    fun `a matching Android package code requires an exact product version`() {
        val code = DaemonVersion.code
        val productVersion = DaemonVersion.productVersion
        assertProtocol { bridgeSessionVersionCode(null, code) }
        assertProtocol { bridgeSessionVersionCode(" ", code) }
        assertProtocol { bridgeSessionVersionCode("$productVersion-preview", code) }
        assertProtocol { bridgeSessionVersionCode("$productVersion ", code) }
    }

    @Test
    fun `a matching product version requires a valid Android package code`() {
        val productVersion = DaemonVersion.productVersion
        assertProtocol { bridgeSessionVersionCode(productVersion, null) }
        assertProtocol { bridgeSessionVersionCode(productVersion, 0) }
        assertProtocol { bridgeSessionVersionCode(productVersion, DaemonVersion.code - 1) }
        assertProtocol { bridgeSessionVersionCode(productVersion, DaemonVersion.code + 1) }
    }

    private fun assertProtocol(block: () -> Int) {
        try {
            block()
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.PROTOCOL, failure.code)
            return
        }
        throw AssertionError("expected a PROTOCOL RpcException")
    }
}
