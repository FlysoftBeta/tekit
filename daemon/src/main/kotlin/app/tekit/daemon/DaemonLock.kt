package app.tekit.daemon

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The single-instance lock: the abstract socket [Endpoints.INSTANCE_LOCK_NAME].
 *
 * [acquire] binds the socket; another process that already bound it makes the call fail, which is
 * how a second daemon notices that it must leave the running instance alone. The holder calls
 * [serve] to answer lock connections:
 *
 * - a peer that only connects is probing whether the daemon runs and gets no reply;
 * - a single [ATTACH_REQUEST] byte asks the daemon to attach to the App again;
 * - a single [HYDRATE_REQUEST] byte asks the daemon to run its hydrate entry;
 * - a single [YIELD_REQUEST] byte asks it to yield; only uid 1000 may send it;
 * - a single [VERSION_REQUEST] byte is answered with the holder's version code as one big-endian int.
 *
 * Every request is authenticated from [LocalSocket.getPeerCredentials]; an unknown peer or byte is
 * logged and ignored, never acted on. The request bytes are intentionally not a process-kill
 * interface: the holder only decides to stop through its own lifecycle.
 */
class DaemonLock private constructor(
    private val server: LocalServerSocket,
    private val appUid: () -> Int?,
) {
    @Volatile
    internal var onAttachRequested: (() -> Unit)? = null

    @Volatile
    internal var onYieldRequested: (() -> Unit)? = null

    @Volatile
    internal var onHydrateRequested: (() -> HydrateAck)? = null

    private val served = AtomicBoolean(false)

    /** Starts accepting lock connections; the callbacks run on this thread. */
    internal fun serve() {
        if (!served.compareAndSet(false, true)) {
            return
        }
        thread(isDaemon = true, name = "tekit-daemon-lock") {
            while (true) {
                val peer = try {
                    server.accept()
                } catch (failure: IOException) {
                    Log.e(TAG, "the lock socket stopped accepting: ${failure.describe()}", failure)
                    return@thread
                }
                try {
                    peer.use(::handle)
                } catch (failure: IOException) {
                    Log.w(TAG, "could not close a lock connection: ${failure.describe()}", failure)
                } catch (failure: RuntimeException) {
                    Log.e(TAG, "a lock connection failed: ${failure.describe()}", failure)
                }
            }
        }
    }

    private fun handle(peer: LocalSocket) {
        val uid = try {
            peer.peerCredentials.uid
        } catch (failure: IOException) {
            Log.w(TAG, "could not read the uid of a lock connection: ${failure.describe()}", failure)
            return
        }
        val app = appUid()
        val mayAttach = uid == Endpoints.SYSTEM_UID || (app != null && uid == app)
        val mayHydrate = uid == Endpoints.SYSTEM_UID || (app != null && uid == app)
        val mayYield = uid == Endpoints.SYSTEM_UID
        if (!mayAttach && !mayYield) {
            Log.w(TAG, "ignoring a lock connection from uid $uid")
            return
        }
        try {
            peer.soTimeout = READ_TIMEOUT_MS
        } catch (failure: IOException) {
            Log.w(TAG, "could not set the lock read timeout: ${failure.describe()}", failure)
            return
        }
        val request = try {
            peer.inputStream.read()
        } catch (failure: IOException) {
            Log.w(TAG, "could not read a lock request from uid $uid: ${failure.describe()}", failure)
            return
        }
        when (request) {
            -1 -> Unit
            ATTACH_REQUEST.toInt() -> if (mayAttach) {
                Log.i(TAG, "the daemon was asked to attach to the App again")
                invoke(onAttachRequested, "attach")
            } else {
                Log.w(TAG, "uid $uid may not ask the daemon to attach")
            }
            HYDRATE_REQUEST.toInt() -> if (mayHydrate) {
                Log.i(TAG, "the daemon was asked to hydrate")
                answerHydrate(peer)
            } else {
                Log.w(TAG, "uid $uid may not ask the daemon to hydrate")
            }
            YIELD_REQUEST.toInt() -> if (mayYield) {
                Log.i(TAG, "the daemon was asked to yield")
                invoke(onYieldRequested, "yield")
            } else {
                Log.w(TAG, "uid $uid may not ask the daemon to yield")
            }
            VERSION_REQUEST.toInt() -> try {
                DataOutputStream(peer.outputStream).apply {
                    writeInt(DaemonVersion.code)
                    flush()
                }
            } catch (failure: IOException) {
                Log.w(TAG, "could not answer a version request: ${failure.describe()}", failure)
            }
            else -> Log.w(TAG, "ignoring lock request $request from uid $uid")
        }
    }

    private fun answerHydrate(peer: LocalSocket) {
        val ack = try {
            onHydrateRequested?.invoke() ?: HydrateAck.UNAVAILABLE
        } catch (failure: Throwable) {
            Log.e(TAG, "the hydrate callback failed: ${failure.describe()}", failure)
            HydrateAck.UNAVAILABLE
        }
        try {
            DataOutputStream(peer.outputStream).apply {
                writeByte(ack.code)
                flush()
            }
        } catch (failure: IOException) {
            Log.w(TAG, "could not answer a hydrate request: ${failure.describe()}", failure)
        }
    }

    private fun invoke(callback: (() -> Unit)?, what: String) {
        if (callback == null) {
            Log.w(TAG, "no $what callback is registered")
            return
        }
        try {
            callback()
        } catch (failure: Throwable) {
            Log.e(TAG, "the $what callback failed: ${failure.describe()}", failure)
        }
    }

    companion object {
        internal const val ATTACH_REQUEST: Byte = 0x41
        internal const val HYDRATE_REQUEST: Byte = 0x48
        internal const val YIELD_REQUEST: Byte = 0x59
        internal const val VERSION_REQUEST: Byte = 0x56

        /**
         * Binds the instance lock. [appUid] supplies the attached App's uid so its attach requests
         * are accepted; until the first attach only uid 1000 may ask for one.
         *
         * A failed bind is classified by probing: when the name still answers, another instance owns
         * it ([LockAcquisition.InUse]); when it does not, the bind failed for a real reason
         * ([LockAcquisition.Failed]).
         */
        internal fun acquire(appUid: () -> Int? = { null }): LockAcquisition {
            val lock = try {
                DaemonLock(LocalServerSocket(Endpoints.INSTANCE_LOCK_NAME), appUid)
            } catch (failure: IOException) {
                return classify(failure)
            } catch (failure: RuntimeException) {
                return classify(failure)
            }
            return LockAcquisition.Acquired(lock)
        }

        /**
         * Asks the holder to yield once, then binds the lock as soon as the holder's exit frees it.
         * Returns null when the name stayed taken for [timeoutMs]. The wait only binds and never
         * probes: connections would pile up on a holder that is busy running its exit hooks.
         */
        internal fun takeOver(timeoutMs: Long, appUid: () -> Int?): DaemonLock? {
            requestYield()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                try {
                    return DaemonLock(LocalServerSocket(Endpoints.INSTANCE_LOCK_NAME), appUid)
                } catch (failure: IOException) {
                    if (System.nanoTime() >= deadline) {
                        Log.e(TAG, "the lock holder did not yield: ${failure.describe()}", failure)
                        return null
                    }
                }
                Thread.sleep(TAKE_OVER_POLL_MS)
            }
        }

        /** The holder's version code, or null when it gives no answer. */
        internal fun holderVersion(): Int? = try {
            LocalSocket().use { socket ->
                socket.connect(address())
                socket.soTimeout = READ_TIMEOUT_MS
                socket.outputStream.write(VERSION_REQUEST.toInt())
                socket.outputStream.flush()
                DataInputStream(socket.inputStream).readInt()
            }
        } catch (failure: IOException) {
            Log.i(TAG, "the lock holder reports no version: ${failure.describe()}")
            null
        }

        private fun classify(failure: Throwable): LockAcquisition {
            if (probe()) {
                Log.i(TAG, "another instance holds ${Endpoints.INSTANCE_LOCK_NAME}")
                return LockAcquisition.InUse
            }
            Log.e(TAG, "could not bind ${Endpoints.INSTANCE_LOCK_NAME}: ${failure.describe()}", failure)
            return LockAcquisition.Failed(failure)
        }

        /** Whether another daemon answers on the lock. A probe writes nothing. */
        fun probe(): Boolean = try {
            LocalSocket().use { it.connect(address()) }
            true
        } catch (failure: IOException) {
            false
        } catch (failure: RuntimeException) {
            false
        }

        /** Asks the running daemon to attach to the App again; false when it is not reachable. */
        fun requestAttach(): Boolean = request(ATTACH_REQUEST)

        /** Asks the running daemon to yield; only uid 1000's request is acted on. */
        fun requestYield(): Boolean = request(YIELD_REQUEST)

        /**
         * Asks the running daemon to hydrate. Null when the holder cannot be reached; an ack
         * otherwise tells the caller whether a job was scheduled or hydration was already active.
         */
        internal fun requestHydrate(): HydrateAck? = try {
            LocalSocket().use { socket ->
                socket.connect(address())
                socket.soTimeout = READ_TIMEOUT_MS
                socket.outputStream.write(HYDRATE_REQUEST.toInt())
                socket.outputStream.flush()
                HydrateAck.fromCode(socket.inputStream.read())
            }
        } catch (failure: IOException) {
            Log.w(TAG, "could not send a hydrate request: ${failure.describe()}", failure)
            null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not send a hydrate request: ${failure.describe()}", failure)
            null
        }

        private fun request(value: Byte): Boolean = try {
            LocalSocket().use { socket ->
                socket.connect(address())
                socket.outputStream.write(value.toInt())
                socket.outputStream.flush()
            }
            true
        } catch (failure: IOException) {
            Log.w(TAG, "could not send a lock request: ${failure.describe()}", failure)
            false
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not send a lock request: ${failure.describe()}", failure)
            false
        }

        private fun address() = LocalSocketAddress(
            Endpoints.INSTANCE_LOCK_NAME,
            LocalSocketAddress.Namespace.ABSTRACT,
        )
    }
}

private const val TAG = "tekit-daemon-lock"
private const val READ_TIMEOUT_MS = 2_000
private const val TAKE_OVER_POLL_MS = 100L

/** The result of [DaemonLock.acquire]: the lock, another instance, or a real bind failure. */
internal sealed interface LockAcquisition {
    class Acquired(val lock: DaemonLock) : LockAcquisition

    data object InUse : LockAcquisition

    class Failed(val cause: Throwable) : LockAcquisition
}

/** The holder's one-byte answer to a hydrate request. */
internal enum class HydrateAck(val code: Int) {
    /** A hydrate job is scheduled or pending. */
    SCHEDULED(0x01),

    /** The daemon is already hydrated or already hydrating. */
    ALREADY(0x02),

    /** The daemon cannot accept the request (stopping or no callback). */
    UNAVAILABLE(0x03),
    ;

    companion object {
        fun fromCode(code: Int): HydrateAck? = entries.firstOrNull { it.code == code }
    }
}
