package app.tekit.state

import android.os.RemoteException
import app.tekit.bridge.ISystemdCallback
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The asynchronous calls of one daemon instance that wait for their reply frame. [close] (the
 * instance died) fails every waiter with [ErrorCode.DISCONNECTED]: the call may have run. A
 * waiter whose coroutine is cancelled just stops waiting; the daemon finishes the call.
 */
internal class PendingReplies(
    private val newCallback: ((String) -> Unit) -> ISystemdCallback = ::BinderCallback,
) {
    private val lock = Any()
    private var open = true
    private val waiting = HashSet<CancellableContinuation<String>>()

    /** Hands a fresh callback to [send] and returns the frame the daemon delivers to it. */
    suspend fun await(send: (ISystemdCallback) -> Unit): String = suspendCancellableCoroutine { waiter ->
        val accepted = synchronized(lock) { open && waiting.add(waiter) }
        if (!accepted) {
            waiter.resumeWithException(disconnected("the daemon went away"))
            return@suspendCancellableCoroutine
        }
        waiter.invokeOnCancellation { synchronized(lock) { waiting.remove(waiter) } }
        val callback = newCallback { frame ->
            if (synchronized(lock) { waiting.remove(waiter) }) waiter.resume(frame)
        }
        try {
            send(callback)
        } catch (error: RemoteException) {
            if (synchronized(lock) { waiting.remove(waiter) }) {
                waiter.resumeWithException(disconnected("Daemon Binder call failed: ${error.describe()}", error))
            }
        }
    }

    fun close() {
        val stranded = synchronized(lock) {
            open = false
            waiting.toList().also { waiting.clear() }
        }
        for (waiter in stranded) waiter.resumeWithException(disconnected("the daemon went away"))
    }

    private fun disconnected(message: String, cause: Throwable? = null) =
        RpcException(ErrorCode.DISCONNECTED, message, cause)

    private class BinderCallback(private val deliver: (String) -> Unit) : ISystemdCallback.Stub() {
        override fun onFrame(frame: String?) {
            if (frame != null) deliver(frame)
        }
    }
}
