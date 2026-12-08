package app.tekit.daemon.core

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Uids
import app.tekit.protocol.describe
import java.io.IOException
import kotlin.concurrent.thread

/**
 * The teksystemd instance lock: the abstract socket [Endpoints.SYSTEMD_LOCK_NAME], held for as long
 * as the process wants to be the instance. Its holder accepts connections on it: a uid-1000 peer
 * that writes [Endpoints.SYSTEMD_YIELD_REQUEST] asks it to yield (the boot entrypoint replacing a
 * running daemon); any other connection is only a probe that the lock is held.
 *
 * The self-update hands the lock over: the holder releases it, starts the next release and watches
 * the lock until that release holds it. A release that never takes it is rolled back by the holder,
 * which takes the lock again.
 */
internal class SystemdLock private constructor(socket: LocalServerSocket) {
    private sealed interface State {
        class Held(val socket: LocalServerSocket) : State

        data object Released : State
    }

    private val guard = Any()

    /** Guarded by [guard]. */
    private var state: State = State.Held(socket)

    @Volatile
    private var onYield: () -> Unit = {}

    /** Serves yield requests and probes while the lock is held; [onYield] runs on the lock thread. */
    fun serve(onYield: () -> Unit) {
        this.onYield = onYield
        val held = synchronized(guard) { state as? State.Held } ?: return
        startServer(held)
    }

    /**
     * Gives the lock up so another instance can take it. A thread blocked in accept keeps the socket
     * bound, so the socket is shut down first to wake it.
     */
    fun release() {
        val held = synchronized(guard) {
            val current = state as? State.Held ?: return
            state = State.Released
            current
        }
        try {
            Os.shutdown(held.socket.fileDescriptor, OsConstants.SHUT_RDWR)
        } catch (failure: ErrnoException) {
            Log.w(TAG, "could not shut the lock socket down: ${failure.describe()}")
        }
        try {
            held.socket.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close the lock socket: ${failure.describe()}")
        }
    }

    /** Takes the lock back after [release]; false when another instance holds it by then. */
    fun reacquire(timeoutMs: Long): Boolean {
        val socket = ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME, timeoutMs) ?: return false
        val held = State.Held(socket)
        synchronized(guard) { state = held }
        startServer(held)
        return true
    }

    private fun startServer(held: State.Held) {
        thread(isDaemon = true, name = "teksystemd-lock") {
            while (true) {
                val peer = try {
                    held.socket.accept()
                } catch (failure: IOException) {
                    val released = synchronized(guard) { state !== held }
                    if (!released) Log.e(TAG, "the lock socket stopped accepting: ${failure.describe()}", failure)
                    return@thread
                }
                val yieldRequested = peer.use { handle(it) }
                if (yieldRequested) onYield()
            }
        }
    }

    /** True for a yield request from uid 1000; a peer that only connects is probing the lock. */
    private fun handle(peer: LocalSocket): Boolean {
        try {
            val uid = peer.peerCredentials.uid
            if (uid != Uids.SYSTEM) {
                Log.w(TAG, "ignoring a lock connection from uid $uid")
                return false
            }
            peer.soTimeout = READ_TIMEOUT_MS
            val request = peer.inputStream.read()
            if (request == -1) return false
            if (request != Endpoints.SYSTEMD_YIELD_REQUEST) {
                Log.w(TAG, "ignoring lock request $request")
                return false
            }
        } catch (failure: IOException) {
            Log.w(TAG, "could not read a lock request: ${failure.describe()}")
            return false
        }
        Log.i(TAG, "a new teksystemd boot asked this instance to yield")
        return true
    }

    companion object {
        private const val TAG = "teksystemd"
        private const val READ_TIMEOUT_MS = 2_000

        /**
         * The boot entrypoint waits this long for a running instance to yield: the instance first
         * lets its running operations finish, for at most [SystemdLifecycle.YIELD_DRAIN_MS].
         */
        private const val TAKEOVER_TIMEOUT_MS = 45_000L

        /**
         * Acquires the lock. With [takeOver] a running holder is asked to yield first; without it
         * the caller only waits out a holder that is handing over (the self update).
         */
        fun acquire(takeOver: Boolean): SystemdLock? {
            if (!takeOver) return ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME)?.let(::SystemdLock)
            ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME, timeoutMs = 0)?.let { return SystemdLock(it) }
            Log.i(TAG, "a teksystemd instance is running; asking it to yield")
            requestYield()
            return ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME, TAKEOVER_TIMEOUT_MS)?.let(::SystemdLock)
        }

        /** Whether some process holds the lock; only meaningful while this process does not. */
        fun isHeldElsewhere(): Boolean = try {
            LocalSocket().use { it.connect(address()) }
            true
        } catch (failure: IOException) {
            false
        }

        private fun requestYield() {
            try {
                LocalSocket().use { socket ->
                    socket.connect(address())
                    socket.outputStream.write(Endpoints.SYSTEMD_YIELD_REQUEST)
                    socket.outputStream.flush()
                }
            } catch (failure: IOException) {
                // The holder may have exited between the failed acquire and the connect; the acquire
                // after this decides.
                Log.w(TAG, "could not ask the running teksystemd to yield: ${failure.describe()}")
            }
        }

        private fun address() = LocalSocketAddress(Endpoints.SYSTEMD_LOCK_NAME, LocalSocketAddress.Namespace.ABSTRACT)
    }
}
