package app.tekit

import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The App-side endpoint of the reverse bridge. The daemon attaches to BridgeProvider; the provider
 * stores the daemon binder here.
 */
object DaemonRegistry {
    private const val TAG = "tekit-app"
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var service: IDaemonService? = null

    @Volatile
    var lastStatus: String = ""
        private set

    fun service(): IDaemonService? = service

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun attach(binder: IDaemonService) {
        service = binder
        runCatching {
            binder.asBinder().linkToDeath({
                Log.w(TAG, "daemon binder died")
                clear()
            }, 0)
        }
        notifyListeners()
        requestStatus()
        ActivationController.onDaemonAttached()
    }

    fun clear() {
        service = null
        notifyListeners()
    }

    fun requestStatus(onResult: ((String) -> Unit)? = null) {
        val current = service
        if (current == null) {
            val frame = """{"ok":false,"message":"daemon 未连接"}"""
            lastStatus = frame
            main.post { onResult?.invoke(frame) }
            return
        }
        Thread({
            val frame = runCatching { current.call("status", "{}") }
                .getOrElse { failure -> """{"ok":false,"message":"${failure.message}"}""" }
            lastStatus = frame
            main.post { onResult?.invoke(frame) }
        }, "app-status").start()
    }

    fun callAsync(method: String, paramsJson: String, onResult: (String) -> Unit) {
        val current = service
        if (current == null) {
            onResult("""{"ok":false,"message":"daemon 未连接"}""")
            return
        }
        val callback = object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String?) {
                val text = frame.orEmpty()
                main.post { onResult(text) }
            }
        }
        current.callAsync(method, paramsJson, callback)
    }

    fun installApk(fd: ParcelFileDescriptor, metadataJson: String, onResult: (String) -> Unit) {
        val current = service
        if (current == null) {
            onResult("""{"ok":false,"message":"daemon 未连接"}""")
            return
        }
        val callback = object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String?) {
                val text = frame.orEmpty()
                main.post { onResult(text) }
            }
        }
        current.installApk(fd, metadataJson, callback)
    }

    fun notifyListeners() {
        main.post { listeners.forEach { it() } }
    }
}
