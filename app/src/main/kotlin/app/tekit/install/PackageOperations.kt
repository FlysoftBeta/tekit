package app.tekit.install

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The process-wide lock of package changes.
 *
 * Installs, uninstalls, claim settlement and teardown share it so each App package plan sees a
 * consistent snapshot of the managed packages and claims. The caller waits for its operation.
 */
internal object PackageOperations {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}
