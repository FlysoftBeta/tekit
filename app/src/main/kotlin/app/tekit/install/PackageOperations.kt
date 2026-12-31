package app.tekit.install

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The process-wide lock of package changes.
 *
 * Installs, uninstalls, catalogue changes, claim settlement, suspension and teardown share it so
 * each App package plan sees a consistent snapshot of the managed packages and claims.
 */
internal object PackageOperations {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }

    /** Runs a suspension request immediately or reports that another package workflow owns the lock. */
    suspend fun tryWithLock(block: suspend () -> Unit): Boolean {
        if (!mutex.tryLock()) return false
        try {
            block()
        } finally {
            mutex.unlock()
        }
        return true
    }
}
