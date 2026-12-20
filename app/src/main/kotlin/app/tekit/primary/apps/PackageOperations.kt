package app.tekit.primary.apps

import app.tekit.primary.PrimaryState
import app.tekit.protocol.describe
import app.tekit.state.AppState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes Main User package operations, catalogue mutations, and install claim settlement.
 */
internal object PackageOperations {
    private val mutex = Mutex()

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}

internal fun PrimaryState.persistPackageChange(message: String, update: (AppState) -> AppState) {
    try {
        persist(update)
    } catch (failure: RuntimeException) {
        throw InstallPackageException("$message：${failure.describe()}", failure)
    }
}

internal fun List<String>.withPackage(packageName: String): List<String> =
    if (packageName in this) this else this + packageName
