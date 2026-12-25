package app.tekit.daemon

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LifecycleFailure
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** The failures of one dehydrate or hydrate-apps transition, in execution order. */
internal class LifecycleReport {
    private val entries = mutableListOf<LifecycleFailure>()

    val failures: List<LifecycleFailure>
        get() = entries.toList()

    val succeeded: Boolean
        get() = entries.isEmpty()

    fun record(step: String, error: RpcError) {
        entries += LifecycleFailure(step, error)
    }

    /** Keeps an [RpcException]'s code, prefixing the operation so the App knows which item failed. */
    fun record(step: String, what: String, failure: Exception) {
        if (failure is RpcException) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code.name
            record(step, RpcError(failure.code, "$what: $detail"))
            return
        }
        record(step, RpcError(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}"))
    }
}

/** Normalizes a package list sent over the lifecycle methods; a blank name is never a package. */
internal fun lifecyclePackages(packages: Collection<String>): List<String> =
    packages.map(String::trim).filter(String::isNotEmpty).distinct()
