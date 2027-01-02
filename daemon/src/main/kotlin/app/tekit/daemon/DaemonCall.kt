package app.tekit.daemon

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** The authenticated attachment and lifecycle permit for an RPC. */
internal class DaemonCall(
    val session: AppSession,
    private val exclusive: Lifecycle.Exclusive?,
) : AbstractCoroutineContextElement(Key) {
    fun requireWritePermit(): Lifecycle.Exclusive {
        val permit = exclusive ?: throw RpcException(ErrorCode.INTERNAL, "the RPC has no write permit")
        permit.requireActive()
        return permit
    }

    companion object Key : CoroutineContext.Key<DaemonCall>
}

internal suspend fun daemonCall(): DaemonCall =
    coroutineContext[DaemonCall] ?: throw RpcException(ErrorCode.INTERNAL, "the RPC has no attached session")
