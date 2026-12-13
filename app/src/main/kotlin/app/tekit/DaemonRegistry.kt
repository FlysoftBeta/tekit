package app.tekit

import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The one place that holds the daemon binder pushed by [BridgeProvider] and watches its death.
 *
 * The App never binds the daemon; the daemon connects to the App through the exported provider.
 * Every consumer (the runtime, the activation service) only observes this registry, so an attach
 * and its death are delivered exactly once and in order.
 */
object DaemonRegistry {
    fun interface Listener {
        fun onDaemonChanged(daemon: IDaemonService?)
    }

    private class Attachment(
        val daemon: IDaemonService,
        val binder: IBinder,
    ) : IBinder.DeathRecipient {
        override fun binderDied() {
            val cleared = synchronized(lock) {
                if (current === this) {
                    current = null
                    true
                } else {
                    false
                }
            }
            if (cleared) {
                notifyListeners(null)
            }
        }
    }

    private val lock = Any()

    @Volatile
    private var current: Attachment? = null

    private val listeners = CopyOnWriteArraySet<Listener>()

    /** The attached daemon, or null while no daemon holds the App's bridge. */
    fun daemon(): IDaemonService? = current?.daemon

    fun isConnected(): Boolean = current != null

    /**
     * Stores [daemon], links its death and notifies every listener. A repeated attach of the same
     * binder replaces the death recipient and notifies again, so the runtime can redo its
     * handshake; a different binder also replaces the previous attachment. A dead binder is
     * rejected with DISCONNECTED.
     */
    fun attach(daemon: IDaemonService) {
        val binder = daemon.asBinder()
        val next = Attachment(daemon, binder)
        try {
            binder.linkToDeath(next, 0)
        } catch (failure: RemoteException) {
            throw RpcException(ErrorCode.DISCONNECTED, "the daemon died while attaching", failure)
        }
        val previous = synchronized(lock) {
            val attached = current
            current = next
            attached
        }
        if (previous != null) {
            unlink(previous)
        }
        notifyListeners(daemon)
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onDaemonChanged(daemon())
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun unlink(attachment: Attachment) {
        try {
            attachment.binder.unlinkToDeath(attachment, 0)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not unlink the daemon death recipient: ${failure.describe()}")
        }
    }

    private fun notifyListeners(daemon: IDaemonService?) {
        listeners.forEach { listener ->
            try {
                listener.onDaemonChanged(daemon)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "a daemon registry listener failed: ${failure.describe()}")
            }
        }
    }

    private const val TAG = "DaemonRegistry"
}
