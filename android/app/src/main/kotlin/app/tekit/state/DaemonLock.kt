package app.tekit.state

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.io.IOException

/**
 * The App's view of the teksystemd instance lock: a connection to the abstract socket succeeds
 * exactly while a daemon holds the lock, so it tells a running daemon from none without any
 * heuristic about when it would attach.
 */
internal object DaemonLock {
    private const val TAG = "DaemonLock"

    /**
     * Asks the daemon that holds the lock to attach to this App; false when no daemon holds it. The
     * holder checks that this process has the App's uid.
     */
    fun requestAttach(): Boolean {
        try {
            LocalSocket().use { socket ->
                socket.connect(LocalSocketAddress(Endpoints.SYSTEMD_LOCK_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                socket.outputStream.write(Endpoints.SYSTEMD_ATTACH_REQUEST)
                socket.outputStream.flush()
            }
            return true
        } catch (failure: IOException) {
            // Refused: nothing holds the lock. A holder that dies between connect and write looks the
            // same, and both mean no daemon is left to attach.
            Log.i(TAG, "No daemon holds the instance lock: ${failure.describe()}")
            return false
        }
    }
}
