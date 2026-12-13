package app.tekit.daemon.teardown

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownFailure
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.describe

/**
 * The steps of one teardown call in execution order.
 *
 * The App sends the steps it selected; execution always follows the enum order because each step
 * depends on the previous one: packages before their rows, rows before the policy, the policy before
 * the settings, and self removal last. Duplicates collapse into one execution.
 */
internal data class TeardownPlan(val steps: List<TeardownStep>) {
    val selfUninstall: Boolean
        get() = TeardownStep.UNINSTALL_SELF in steps

    companion object {
        fun of(requested: Collection<TeardownStep>): TeardownPlan {
            if (requested.isEmpty()) {
                throw RpcException(ErrorCode.BAD_REQUEST, "teardown needs at least one step")
            }
            return TeardownPlan(TeardownStep.entries.filter { it in requested })
        }
    }
}

/** Package-list normalization shared by the steps; a blank string never names a package. */
internal object TeardownPackages {
    fun clean(packages: Collection<String>): List<String> =
        packages.map(String::trim).filter(String::isNotEmpty).distinct()

    /** The managed packages eligible for uninstall; tekit removes itself only in the last step. */
    fun uninstallable(managedApps: Collection<String>): List<String> =
        clean(managedApps).filter { it != Endpoints.APP_PACKAGE }

    /** The packages plus tekit itself, once each. */
    fun withSelf(packages: Collection<String>): List<String> =
        (clean(packages) + Endpoints.APP_PACKAGE).distinct()
}

/**
 * The failures of one teardown run, in execution order.
 *
 * Every failed item is recorded while the remaining items and steps still run. A non-empty list
 * means the run must not remove tekit: the App shows the items and retries them.
 */
internal class TeardownReport {
    private val entries = mutableListOf<TeardownFailure>()

    val failures: List<TeardownFailure>
        get() = entries.toList()

    val succeeded: Boolean
        get() = entries.isEmpty()

    fun record(step: TeardownStep, error: RpcError) {
        entries += TeardownFailure(step, error)
    }

    /**
     * Converts one failed operation. An [RpcException] keeps its code and message, prefixed with
     * the operation so the App can tell which item of the step failed; anything else is an
     * [ErrorCode.INTERNAL] failure described from the throwable.
     */
    fun record(step: TeardownStep, what: String, failure: Exception) {
        if (failure is RpcException) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code.name
            record(step, RpcError(failure.code, "$what: $detail"))
            return
        }
        record(step, RpcError(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}"))
    }
}
