package app.tekit.daemon

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The single-instance lock: the abstract socket [Endpoints.INSTANCE_LOCK_NAME]. Connecting and
 * closing probes for a holder. Only a peer with [Endpoints.SYSTEM_UID] can request yield, and the
 * holder handles that request through its own lifecycle.
 */
internal class DaemonLock private constructor(private val server: LocalServerSocket) {
    /** Starts accepting lock connections and handles yield requests on the accept thread. */
    fun serve(onYieldRequested: () -> Unit) {
        thread(isDaemon = true, name = "tekit-daemon-lock") {
            while (true) {
                val peer = try {
                    server.accept()
                } catch (failure: IOException) {
                    Log.e(TAG, "the lock socket stopped accepting: ${failure.describe()}", failure)
                    return@thread
                }
                try {
                    peer.use { handle(it, onYieldRequested) }
                } catch (failure: IOException) {
                    Log.w(TAG, "could not handle a lock connection: ${failure.describe()}", failure)
                } catch (failure: RuntimeException) {
                    Log.e(TAG, "a lock connection failed: ${failure.describe()}", failure)
                }
            }
        }
    }

    private fun handle(peer: LocalSocket, onYieldRequested: () -> Unit) {
        if (peer.peerCredentials.uid != Endpoints.SYSTEM_UID) {
            return
        }
        peer.soTimeout = READ_TIMEOUT_MS
        when (val request = peer.inputStream.read()) {
            -1 -> Unit
            YIELD_REQUEST -> {
                Log.i(TAG, "the daemon was asked to yield")
                onYieldRequested()
            }
            else -> Log.w(TAG, "ignoring lock request $request")
        }
    }

    companion object {
        /** Binds the lock, or returns null when another instance holds it. */
        fun acquire(): DaemonLock? = try {
            bind()
        } catch (failure: IOException) {
            if (!probe()) {
                throw IllegalStateException(
                    "could not bind ${Endpoints.INSTANCE_LOCK_NAME}: ${failure.describe()}",
                    failure,
                )
            }
            Log.i(TAG, "another instance holds ${Endpoints.INSTANCE_LOCK_NAME}")
            null
        }

        /** Asks the holder to yield once, then waits up to [timeoutMs] for the name to be freed. */
        fun takeOver(timeoutMs: Long): DaemonLock {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            requestYield()
            while (true) {
                try {
                    return bind()
                } catch (failure: IOException) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (remainingMs <= 0L) {
                        throw IllegalStateException(
                            "the running tekit-daemon did not yield within ${timeoutMs}ms",
                            failure,
                        )
                    }
                    Thread.sleep(minOf(TAKE_OVER_POLL_MS, remainingMs))
                }
            }
        }

        private fun bind() = DaemonLock(LocalServerSocket(Endpoints.INSTANCE_LOCK_NAME))

        private fun probe(): Boolean = try {
            LocalSocket().use { it.connect(address()) }
            true
        } catch (_: IOException) {
            false
        }

        private fun requestYield() {
            try {
                LocalSocket().use { socket ->
                    socket.connect(address())
                    // Android 9 flush waits for the peer to read. A single unbuffered write queues the request.
                    socket.outputStream.write(YIELD_REQUEST)
                }
            } catch (failure: IOException) {
                Log.w(TAG, "could not send the yield request: ${failure.describe()}", failure)
            }
        }

        private fun address() = LocalSocketAddress(
            Endpoints.INSTANCE_LOCK_NAME,
            LocalSocketAddress.Namespace.ABSTRACT,
        )
    }
}

private const val TAG = "tekit-daemon-lock"
private const val YIELD_REQUEST = 0x59
private const val READ_TIMEOUT_MS = 2_000
private const val TAKE_OVER_POLL_MS = 100L
