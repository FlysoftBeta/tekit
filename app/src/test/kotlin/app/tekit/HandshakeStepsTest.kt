package app.tekit

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HandshakeStepsTest {
    @Test
    fun `an unknown method is tolerated`() {
        assertNull(
            HandshakeSteps.failureMessage(
                RpcException(ErrorCode.UNKNOWN_METHOD, "unknown method"),
                "推送策略失败",
            ),
        )
    }

    @Test
    fun `a failed step reports its prefix and failure`() {
        assertEquals(
            "读取权限状态失败：permission denied",
            HandshakeSteps.failureMessage(
                RpcException(ErrorCode.PERMISSION_DENIED, "permission denied"),
                "读取权限状态失败",
            ),
        )
    }
}
