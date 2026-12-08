package app.tekit.daemon.core

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.RpcException
import app.tekit.protocol.Uids
import app.tekit.protocol.describe
import java.io.IOException
import kotlin.concurrent.thread

/**
 * The teksystemd instance lock: the abstract socket [Endpoints.SYSTEMD_LOCK_NAME], held for as long
 * as the process wants to be the instance. Its holder accepts connections on it: a uid-1000 peer
 * that writes [Endpoints.SYSTEMD_YIELD_REQUEST] asks it to yield (the boot entrypoint replacing a
 * running daemon), and a peer with the App's uid that writes [Endpoints.SYSTEMD_ATTACH_REQUEST]
 * asks it to attach to the App again; any other connection is only a probe that the lock is held.
 *
 * The self-update hands the lock over: the holder releases it, starts the next release and watches
 * the lock until that release holds it. A release that never takes it is rolled back by the holder,
 * which takes the lock again.
 */
internal class SystemdLock private constructor(socket: LocalServerSocket) : SystemdLifecycle.InstanceLock {
    private sealed interface State {
        class Held(val socket: LocalServerSocket) : State

        data object Released : State
    }

    private val guard = Any()

    /** Guarded by [guard]. */
    private var state: State = State.Held(socket)

    @Volatile
    private var onYield: () -> Unit = {}

    @Volatile
    private var onAttach: () -> Unit = {}

    /** Serves requests and probes while the lock is held; the callbacks run on the lock thread. */
    override fun serve(onYield: () -> Unit, onAttach: () -> Unit) {
        this.onYield = onYield
        this.onAttach = onAttach
        val held = synchronized(guard) { state as? State.Held } ?: return
        startServer(held)
    }

    /**
     * Gives the lock up so another instance can take it. A thread blocked in accept keeps the socket
     * bound, so the socket is shut down first to wake it.
     */
    override fun release() {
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

    override fun reacquire(timeoutMs: Long): Boolean {
        val socket = ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME, timeoutMs) ?: return false
        val held = State.Held(socket)
        synchronized(guard) { state = held }
        startServer(held)
        return true
    }

    override fun isHeldElsewhere(): Boolean = try {
        LocalSocket().use { it.connect(address()) }
        true
    } catch (failure: IOException) {
        false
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
                when (peer.use { handle(it) }) {
                    Request.YIELD -> onYield()
                    Request.ATTACH -> onAttach()
                    Request.NONE -> Unit
                }
            }
        }
    }

    private enum class Request { NONE, YIELD, ATTACH }

    /** The request a peer made; a peer that only connects is probing the lock. */
    private fun handle(peer: LocalSocket): Request {
        try {
            val uid = peer.peerCredentials.uid
            // Only these two peers are read from: anyone else could hold the lock thread for the
            // read timeout.
            val fromSystem = uid == Uids.SYSTEM
            if (!fromSystem && uid != appUid()) {
                Log.w(TAG, "ignoring a lock connection from uid $uid")
                return Request.NONE
            }
            peer.soTimeout = READ_TIMEOUT_MS
            return when (val request = peer.inputStream.read()) {
                -1 -> Request.NONE
                Endpoints.SYSTEMD_YIELD_REQUEST if fromSystem -> {
                    Log.i(TAG, "a new teksystemd boot asked this instance to yield")
                    Request.YIELD
                }
                Endpoints.SYSTEMD_ATTACH_REQUEST if !fromSystem -> {
                    Log.i(TAG, "the App asked this instance to attach")
                    Request.ATTACH
                }
                else -> {
                    Log.w(TAG, "ignoring lock request $request from uid $uid")
                    Request.NONE
                }
            }
        } catch (failure: IOException) {
            Log.w(TAG, "could not read a lock request: ${failure.describe()}")
            return Request.NONE
        } catch (failure: RpcException) {
            Log.w(TAG, "could not resolve the App uid for a lock connection: ${failure.describe()}")
            return Request.NONE
        }
    }

    private fun appUid(): Int = Framework.packageUid(Endpoints.APP_PACKAGE, Endpoints.USER_ID)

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
