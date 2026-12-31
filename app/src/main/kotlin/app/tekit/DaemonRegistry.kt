package app.tekit

import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.util.concurrent.atomic.AtomicInteger

/**
 * The one place that holds the daemon binder pushed by [BridgeProvider] and watches its death.
 *
 * The App never binds the daemon; the daemon connects to the App through the exported provider.
 * Changes and listener notifications are queued under the same lock. One dispatcher delivers
 * notifications in publication order, with listener code running outside the lock.
 */
object DaemonRegistry {
    fun interface Listener {
        fun onDaemonChanged(daemon: IDaemonService?)
    }

    private class Attachment(
        val daemon: IDaemonService,
        val binder: IBinder,
    ) : IBinder.DeathRecipient {
        var dead = false

        override fun binderDied() {
            val dispatch = synchronized(lock) {
                dead = true
                if (current === this) {
                    current = superseded.removeLastOrNull()
                    enqueueNotificationLocked()
                } else {
                    superseded.remove(this)
                    false
                }
            }
            if (dispatch) dispatchNotifications()
        }
    }

    private class Subscription(val listener: Listener)

    private class Notification(
        val daemon: IDaemonService?,
        val subscriptions: List<Subscription>,
    )

    private val lock = Any()

    @Volatile
    private var current: Attachment? = null

    /**
     * Live attachments that a different daemon replaced, oldest first. Two daemons overlap while
     * one hands over to the other and may attach in either order; when the current one exits, the
     * survivor is current again, because it does not attach a second time by itself.
     */
    private val superseded = ArrayList<Attachment>()

    private val attachesInFlight = AtomicInteger()

    private val listeners = LinkedHashMap<Listener, Subscription>()
    private val notifications = ArrayDeque<Notification>()
    private var dispatching = false

    /** The attached daemon, or null while no daemon holds the App's bridge. */
    fun daemon(): IDaemonService? = current?.daemon

    fun isConnected(): Boolean = current != null

    /** Whether a daemon is inside its attach call; the first one hashes the whole APK. */
    fun isAttaching(): Boolean = attachesInFlight.get() > 0

    /** Runs the body of one attach call, reported by [isAttaching]. */
    internal fun <T> attaching(block: () -> T): T {
        attachesInFlight.incrementAndGet()
        try {
            return block()
        } finally {
            attachesInFlight.decrementAndGet()
        }
    }

    /**
     * Stores [daemon], links its death and notifies every listener. A repeated attach of the same
     * binder replaces the death recipient and notifies again, so the runtime can redo its
     * handshake; a different binder supersedes the previous attachment. A dead binder is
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
        val publication = synchronized(lock) {
            if (next.dead) return@synchronized null
            current?.let(superseded::add)
            current = next
            val stale = superseded.filter { it.binder === binder }
            superseded.removeAll(stale)
            stale to enqueueNotificationLocked()
        }
        if (publication == null) {
            unlink(next)
            throw RpcException(ErrorCode.DISCONNECTED, "the daemon died while attaching")
        }
        val (stale, dispatch) = publication
        stale.forEach(::unlink)
        if (dispatch) dispatchNotifications()
    }

    fun addListener(listener: Listener) {
        val dispatch = synchronized(lock) {
            val subscription = Subscription(listener)
            listeners[listener] = subscription
            enqueueNotificationLocked(listOf(subscription))
        }
        if (dispatch) dispatchNotifications()
    }

    fun removeListener(listener: Listener) {
        synchronized(lock) { listeners.remove(listener) }
    }

    private fun unlink(attachment: Attachment) {
        try {
            attachment.binder.unlinkToDeath(attachment, 0)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not unlink the daemon death recipient: ${failure.describe()}")
        }
    }

    private fun enqueueNotificationLocked(subscriptions: List<Subscription> = listeners.values.toList()): Boolean {
        if (subscriptions.isEmpty()) return false
        notifications.addLast(Notification(current?.daemon, subscriptions))
        if (dispatching) return false
        dispatching = true
        return true
    }

    private fun dispatchNotifications() {
        while (true) {
            val notification = synchronized(lock) {
                notifications.removeFirstOrNull() ?: run {
                    dispatching = false
                    return
                }
            }
            for (subscription in notification.subscriptions) {
                val listener = subscription.listener
                if (synchronized(lock) { listeners[listener] !== subscription }) continue
                try {
                    listener.onDaemonChanged(notification.daemon)
                } catch (failure: RuntimeException) {
                    Log.w(TAG, "a daemon registry listener failed: ${failure.describe()}")
                }
            }
        }
    }

    private const val TAG = "DaemonRegistry"
}
