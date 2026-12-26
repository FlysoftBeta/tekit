package app.tekit

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HydrateApplyCompatibilityTest {
    @Test
    fun legacyGateAndUnknownMethodPermitTheTwoStepHandshake() {
        assertTrue(RpcException(ErrorCode.UNKNOWN_METHOD, "unknown method").canUseLegacyHydrateHandshake())
        assertTrue(
            RpcException(
                ErrorCode.UNAVAILABLE,
                "system.hydrateApply is not available while tekit-daemon is HYDRATING",
            ).canUseLegacyHydrateHandshake(),
        )
    }

    @Test
    fun busyDisconnectedAndInapplicablePeersDoNotTriggerFallback() {
        assertFalse(RpcException(ErrorCode.UNAVAILABLE, "daemon busy").canUseLegacyHydrateHandshake())
        assertFalse(RpcException(ErrorCode.DISCONNECTED, "reply lost").canUseLegacyHydrateHandshake())
        assertFalse(
            RpcException(
                ErrorCode.UNAVAILABLE,
                "system.hydrateApply is not available while tekit-daemon is HYDRATED",
            ).canUseLegacyHydrateHandshake(),
        )
    }
}
