package app.tekit

import android.os.IBinder
import app.tekit.bridge.IDaemonService
import app.tekit.client.DaemonSession
import app.tekit.client.canUseLegacyDevicePolicy
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonSessionTest {
    @Test
    fun policyFallbackRequiresAnUnsupportedMethodOrLegacyHydrationGate() {
        val method = Methods.SystemPolicyV2.name
        assertTrue(RpcException(ErrorCode.UNKNOWN_METHOD, "no method $method").canUseLegacyDevicePolicy())
        assertTrue(
            RpcException(ErrorCode.UNAVAILABLE, "$method is not available while tekit-daemon is APP_READY")
                .canUseLegacyDevicePolicy(),
        )
        assertFalse(RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is busy").canUseLegacyDevicePolicy())
    }

    @Test
    fun aReplacedPeerCannotStartNegotiationOnItsReplacement() = runBlocking {
        val first = daemon()
        var current = first
        val session = DaemonSession(DaemonClient { current }, first)
        current = daemon()

        val failure = runCatching { session.readStatus() }.exceptionOrNull() as RpcException

        assertEquals(ErrorCode.DISCONNECTED, failure.code)
    }

    @Test
    fun laterHandshakeCallsRejectTheReplacementPeer() = runBlocking {
        val first = daemon()
        var current = first
        val session = DaemonSession(DaemonClient { current }, first)
        current = daemon()

        val failure = runCatching { session.call(Methods.SystemPermissions, Unit) }
            .exceptionOrNull() as RpcException

        assertEquals(ErrorCode.DISCONNECTED, failure.code)
    }

    @Test
    fun aCancelledHandshakeDoesNotLinkTheBinderOrSendAnRpc() = runBlocking {
        val service = daemon()
        val session = DaemonSession(DaemonClient { service }, service)
        var cancelled = false

        launch {
            currentCoroutineContext().cancel()
            cancelled = runCatching { session.readStatus() }.exceptionOrNull() is CancellationException
        }.join()

        assertTrue(cancelled)
    }

    private fun daemon(): IDaemonService {
        val binder = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IBinder::class.java)) {
                proxy, method, args ->
            if (method.name == "equals") proxy === args[0]
            else throw AssertionError("Unexpected binder call ${method.name}")
        } as IBinder
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IDaemonService::class.java)) {
                _, method, _ ->
            if (method.name == "asBinder") binder
            else throw AssertionError("Unexpected daemon call ${method.name}")
        } as IDaemonService
    }
}
