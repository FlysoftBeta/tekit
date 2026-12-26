package app.tekit.daemon.system

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.widget.Toast

/** Best-effort text feedback using the daemon's system identity. */
internal class DaemonToast(private val context: Context) {
    private var thread: HandlerThread? = null

    @Synchronized
    fun show(text: CharSequence) {
        try {
            val worker = thread?.takeIf { it.isAlive } ?: startThread()
            val looper = worker.looper ?: return
            Handler(looper).post {
                try {
                    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
                } catch (failure: RuntimeException) {
                    Log.w(TAG, "could not show toast", failure)
                }
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not schedule toast", failure)
        }
    }

    private fun startThread(): HandlerThread {
        // On older Android versions the toast callback adds a window on the caller's Looper.
        // Isolate asynchronous window failures from the daemon's main Looper.
        return HandlerThread("tekit-toast").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure ->
                Log.w(TAG, "toast callback failed", failure)
            }
            start()
            thread = this
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-toast"
    }
}
