package app.tekit.daemon.core

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Uids
import app.tekit.protocol.describe
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * The teksystemd instance lock. Its holder accepts connections on the lock socket: a uid-1000 peer
 * that writes [Endpoints.SYSTEMD_YIELD_REQUEST] makes it exit. The boot entrypoint uses this to
 * replace a runtime daemon that is still running when the installer redeploys.
 */
internal object SystemdLock {
    /**
     * Acquires the lock. With [takeOver] a running holder is asked to yield first; without it the
     * caller only waits out a holder that is already shutting down (the self-update handover).
     */
    fun acquire(takeOver: Boolean): LocalServerSocket? {
        if (!takeOver) return ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME)
        ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME, timeoutMs = 0)?.let { return it }
        Log.i(TAG, "a teksystemd instance is running; asking it to yield")
        requestYield()
        return ProcessLock.acquire(Endpoints.SYSTEMD_LOCK_NAME)
    }

    /** Serves yield requests on the held [lock] for the rest of the process. */
    fun serve(lock: LocalServerSocket) {
        thread(isDaemon = true, name = "teksystemd-lock") {
            while (true) {
                val peer = try {
                    lock.accept()
                } catch (failure: IOException) {
                    Log.e(TAG, "the lock socket stopped accepting: ${failure.describe()}", failure)
                    return@thread
                }
                peer.use { handle(it) }
            }
        }
    }

    private fun handle(peer: LocalSocket) {
        try {
            val uid = peer.peerCredentials.uid
            if (uid != Uids.SYSTEM) {
                Log.w(TAG, "ignoring a lock connection from uid $uid")
                return
            }
            peer.soTimeout = READ_TIMEOUT_MS
            val request = peer.inputStream.read()
            if (request != Endpoints.SYSTEMD_YIELD_REQUEST) {
                Log.w(TAG, "ignoring lock request $request")
                return
            }
        } catch (failure: IOException) {
            Log.w(TAG, "could not read a lock request: ${failure.describe()}")
            return
        }
        Log.i(TAG, "a new teksystemd boot asked this instance to yield; exiting")
        exitProcess(0)
    }

    private fun requestYield() {
        try {
            LocalSocket().use { socket ->
                val address = LocalSocketAddress(
                    Endpoints.SYSTEMD_LOCK_NAME,
                    LocalSocketAddress.Namespace.ABSTRACT,
                )
                socket.connect(address)
                socket.outputStream.write(Endpoints.SYSTEMD_YIELD_REQUEST)
                socket.outputStream.flush()
            }
        } catch (failure: IOException) {
            // The holder may have exited between the failed acquire and the connect; the acquire
            // below decides.
            Log.w(TAG, "could not ask the running teksystemd to yield: ${failure.describe()}")
        }
    }

    private const val TAG = "teksystemd"
    private const val READ_TIMEOUT_MS = 2_000
}
