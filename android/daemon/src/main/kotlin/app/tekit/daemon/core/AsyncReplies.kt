package app.tekit.daemon.core

import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.ISystemdCallback
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.describe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Runs the App's asynchronous bridge calls in [scope], off the binder thread, and delivers each
 * result frame to the caller's callback.
 */
internal class AsyncReplies(private val scope: CoroutineScope) {
    /**
     * Runs [block] and sends its frame to [callback]; [onDone] runs afterwards whatever happened
     * and is where the call's resources are released. The coroutine starts atomically so [onDone]
     * runs even when [scope] was cancelled in the meantime. A call without a callback has nobody to
     * answer and is not run.
     */
    fun reply(callback: ISystemdCallback?, onDone: () -> Unit = {}, block: suspend () -> Frame) {
        if (callback == null) {
            onDone()
            return
        }
        scope.launch(Dispatchers.IO, CoroutineStart.ATOMIC) {
            try {
                deliver(callback, block())
            } finally {
                onDone()
            }
        }
    }

    private fun deliver(callback: ISystemdCallback, frame: Frame) {
        try {
            callback.onFrame(FrameCodec.encode(frame))
        } catch (failure: RemoteException) {
            // The App went away; the method has run, its reply has no reader.
            Log.d(TAG, "the App dropped a reply: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "teksystemd-bridge"
    }
}
