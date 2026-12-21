package app.tekit.ipc

import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import app.tekit.BridgeProvider
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns the Daemon Binders delivered by [BridgeProvider] for the current management access epoch. */
object DaemonRegistry {
    fun interface Listener {
        fun onDaemonChanged(daemon: IDaemonService?)
    }

    /** One turn as the active attachment, including when a surviving Binder becomes active again. */
    internal class Attachment(val daemon: IDaemonService, val generation: Long)

    private class LinkedDaemon(
        val daemon: IDaemonService,
        val binder: IBinder,
    ) : IBinder.DeathRecipient {
        var dead = false

        override fun binderDied() {
            val epoch = synchronized(lock) {
                dead = true
                superseded.remove(this)
                if (current !== this) return
                val epoch = managementAccessEpoch
                select(superseded.removeLastOrNull())
                epoch
            }
            notifyListeners(epoch)
        }

        fun unlink() {
            try {
                binder.unlinkToDeath(this, 0)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not unlink the daemon death recipient: ${failure.describe()}")
            }
        }
    }

    private val lock = Any()
    private var current: LinkedDaemon? = null
    private var generation = 0L
    private var managementAccessEpoch = 0L
    private val superseded = ArrayList<LinkedDaemon>()
    private val mutableAttachment = MutableStateFlow<Attachment?>(null)
    internal val attachments = mutableAttachment.asStateFlow()

    private val attachesInFlight = AtomicInteger()
    private val listeners = CopyOnWriteArraySet<Listener>()

    internal fun attachment(): Attachment? = attachments.value

    fun daemon(): IDaemonService? = attachment()?.daemon

    fun isConnected(): Boolean = attachment() != null

    /** Whether a daemon is inside its attach call; the first one hashes the whole APK. */
    fun isAttaching(): Boolean = attachesInFlight.get() > 0

    internal fun <T> attaching(block: () -> T): T {
        attachesInFlight.incrementAndGet()
        try {
            return block()
        } finally {
            attachesInFlight.decrementAndGet()
        }
    }

    internal fun currentManagementAccessEpoch(): Long = synchronized(lock) { managementAccessEpoch }

    internal fun attach(
        daemon: IDaemonService,
        expectedManagementAccessEpoch: Long = currentManagementAccessEpoch(),
    ) {
        val next = LinkedDaemon(daemon, daemon.asBinder())
        try {
            next.binder.linkToDeath(next, 0)
        } catch (failure: RemoteException) {
            throw RpcException(ErrorCode.DISCONNECTED, "the daemon died while attaching", failure)
        }
        val stale = try {
            synchronized(lock) {
                if (expectedManagementAccessEpoch != managementAccessEpoch) {
                    throw SecurityException("management access changed during daemon attach")
                }
                if (next.dead) throw RpcException(ErrorCode.DISCONNECTED, "the daemon died while attaching")
                current?.let(superseded::add)
                val replaced = superseded.filter { it.binder === next.binder }
                superseded.removeAll(replaced)
                select(next)
                replaced
            }
        } catch (failure: RuntimeException) {
            next.unlink()
            throw failure
        }
        stale.forEach(LinkedDaemon::unlink)
        notifyListeners(expectedManagementAccessEpoch)
    }

    /**
     * Withdraws published and fallback attachments after local management access is lost.
     * The state flow reports disconnection. Activation listeners receive Binder death events.
     */
    internal fun invalidateManagementAccess() {
        val detached = synchronized(lock) {
            managementAccessEpoch++
            val linked = superseded.toMutableList()
            current?.let(linked::add)
            superseded.clear()
            select(null)
            linked
        }
        detached.forEach(LinkedDaemon::unlink)
    }

    private fun select(next: LinkedDaemon?) {
        current = next
        mutableAttachment.value = next?.let { Attachment(it.daemon, ++generation) }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onDaemonChanged(daemon())
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun notifyListeners(expectedManagementAccessEpoch: Long) {
        for (listener in listeners) {
            val daemon = synchronized(lock) {
                if (expectedManagementAccessEpoch != managementAccessEpoch) return
                current?.daemon
            }
            try {
                listener.onDaemonChanged(daemon)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "a daemon registry listener failed: ${failure.describe()}")
            }
        }
    }

    private const val TAG = "DaemonRegistry"
}
