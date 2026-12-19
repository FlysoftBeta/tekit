package app.tekit.primary.apps

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The process-wide lock of package changes.
 *
 * Managed installs/uninstalls and system-app installs/uninstalls share it, so two operations never
 * interleave their catalogue and package writes. There is no background worker: the caller waits for
 * the operation to finish.
 */
internal object PackageOperations {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}
