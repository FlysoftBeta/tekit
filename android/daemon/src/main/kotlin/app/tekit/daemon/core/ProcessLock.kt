package app.tekit.daemon.core

import android.net.LocalServerSocket
import java.io.IOException

/**
 * The abstract-socket instance lock every daemon role uses. The socket lives only as long as the
 * process, so a killed daemon leaves no stale lock behind.
 *
 * Acquisition retries briefly: the updater spawns the replacement teksystemd while the old process
 * is still shutting down, and a lock conflict there must not lose the handover.
 */
internal object ProcessLock {
    fun acquire(name: String, timeoutMs: Long = HANDOVER_TIMEOUT_MS): LocalServerSocket? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                return LocalServerSocket(name)
            } catch (failure: IOException) {
                if (System.currentTimeMillis() >= deadline) return null
                try {
                    Thread.sleep(RETRY_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    private const val HANDOVER_TIMEOUT_MS = 5_000L
    private const val RETRY_MS = 100L
}
