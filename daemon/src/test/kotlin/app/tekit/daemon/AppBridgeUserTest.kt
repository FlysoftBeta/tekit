package app.tekit.daemon

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Test

class AppBridgeUserTest {
    @Test
    fun `a reply for the target user is accepted`() {
        assertEquals(10, bridgeSessionUserId(10, 10))
        assertEquals(Endpoints.USER_ID, bridgeSessionUserId(Endpoints.USER_ID, Endpoints.USER_ID))
    }

    @Test
    fun `a reply without a user is accepted only for the main target`() {
        assertEquals(Endpoints.USER_ID, bridgeSessionUserId(null, Endpoints.USER_ID))
        assertProtocol { bridgeSessionUserId(null, 10) }
    }

    @Test
    fun `a reply from another user is rejected`() {
        assertProtocol { bridgeSessionUserId(0, 10) }
        assertProtocol { bridgeSessionUserId(10, Endpoints.USER_ID) }
        assertProtocol { bridgeSessionUserId(11, 10) }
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
