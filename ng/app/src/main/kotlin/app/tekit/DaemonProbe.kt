package app.tekit

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Probes tekit-daemon's single-instance lock from the App process.
 *
 * The lock is the abstract socket [Endpoints.INSTANCE_LOCK_NAME]: a connection succeeds exactly
 * while a daemon holds it, so the probe distinguishes a running daemon from none. A successful
 * connection also carries [ATTACH_REQUEST], which makes the daemon call the App's bridge provider
 * again. The daemon replies nothing; the caller observes [DaemonRegistry] for the attach.
 */
object DaemonProbe {
    /**
     * The attach request byte. It must match the daemon's `DaemonLock.ATTACH_REQUEST`; the daemon
     * authenticates the sender by uid, so only the App or uid 1000 may use it.
     */
    internal const val ATTACH_REQUEST: Byte = 0x41

    /**
     * Connects to the instance lock and asks a running daemon to attach to the App.
     *
     * Returns false when no daemon holds the lock. This is blocking I/O; callers run it on a
     * background thread. [timeoutMs] bounds how long the caller waits for the connect and write;
     * the lock is an abstract socket, so a connect usually succeeds or is refused immediately.
     */
    fun probeAndRequestAttach(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        val timeout = timeoutMs.coerceAtLeast(1L)
        val result = AtomicBoolean(false)
        val finished = CountDownLatch(1)
        // LocalSocket's public timed connect throws UnsupportedOperationException, so the bound is
        // a wait around the connect instead of a socket option.
        thread(isDaemon = true, name = "daemon-probe") {
            try {
                result.set(requestAttach())
            } finally {
                finished.countDown()
            }
        }
        return try {
            if (finished.await(timeout, TimeUnit.MILLISECONDS)) {
                result.get()
            } else {
                Log.d(TAG, "the instance lock probe timed out after ${timeout}ms")
                false
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun requestAttach(): Boolean = try {
        LocalSocket().use { socket ->
            socket.connect(address())
            socket.outputStream.write(ATTACH_REQUEST.toInt())
            socket.outputStream.flush()
        }
        true
    } catch (failure: IOException) {
        Log.d(TAG, "no daemon answers the instance lock: ${failure.describe()}")
        false
    } catch (failure: RuntimeException) {
        Log.d(TAG, "the instance lock probe failed: ${failure.describe()}", failure)
        false
    }

    private fun address() = LocalSocketAddress(
        Endpoints.INSTANCE_LOCK_NAME,
        LocalSocketAddress.Namespace.ABSTRACT,
    )

    private const val DEFAULT_TIMEOUT_MS = 3_000L
    private const val TAG = "DaemonProbe"
}
