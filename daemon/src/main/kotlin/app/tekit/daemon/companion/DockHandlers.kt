package app.tekit.daemon.companion

import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonTarget
import app.tekit.daemon.profile.ProfileDevices
import app.tekit.daemon.requireActivityComponent
import app.tekit.daemon.startActivityArguments
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The fixed target of `dock.open` and the pure guards the handler applies.
 *
 * The target is the managed Primary's product dock, never a caller-chosen component and never a
 * main-user activity. The launch is allowed only while a main-user Companion session is attached
 * and only for the daemon's managed target user.
 */
internal object DockOpenRules {
    const val COMPONENT = "app.tekit/app.tekit.DockActivity"

    /** The dock bridge belongs to the Companion session; without it there is no caller to serve. */
    fun allowsSession(companionAttached: Boolean): Boolean = companionAttached

    /** The target user of the launch, or null when it is not a managed profile user. */
    fun targetUser(targetUserId: Int, managedUserIds: Set<Int>): Int? =
        targetUserId.takeIf { DaemonTarget.isValid(it) && it in managedUserIds }
}

/**
 * `dock.open`: the main-user Companion's Assistant entry asks the daemon to open the managed
 * Primary's fixed `DockActivity`.
 *
 * The call carries no parameters, no component and no product data; the handler starts only
 * [DockOpenRules.COMPONENT] in the daemon's managed target with the same `am start -W` command the
 * system activity start uses. It is not an exclusive operation: it writes no product, MDM or
 * setting state. The Companion session is the intended caller through [CompanionMethods]; the
 * handler also requires that a Companion session is attached and that the target is still a
 * managed profile of the main user. The fixed `am start -W` argv and component validation are the
 * same helpers `system.startActivity` uses.
 */
internal class DockHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.DockOpen) { open() }
    }

    private fun open() {
        if (!DockOpenRules.allowsSession(runtime.companionSession != null)) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "only the companion session may open the dock",
            )
        }
        val managed = ProfileDevices(runtime.system)
            .profiles(Endpoints.USER_ID)
            .filter { it.managed }
            .mapTo(HashSet()) { it.userId }
        val userId = DockOpenRules.targetUser(runtime.targetUserId, managed)
            ?: throw RpcException(
                ErrorCode.BAD_REQUEST,
                "dock.open requires the daemon's managed target user",
            )
        startDockActivity(userId)
    }

    /**
     * Runs the shared `am start -W` shape for the fixed dock component as uid 1000. A nonzero
     * exit carries the tail of the combined output, which names the failure.
     */
    private fun startDockActivity(userId: Int) {
        val component = requireActivityComponent(DockOpenRules.COMPONENT)
        val process = try {
            ProcessBuilder(startActivityArguments(component, userId))
                .redirectErrorStream(true)
                .start()
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not run am for $component: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "not allowed to run am for $component: ${failure.describe()}",
                failure,
            )
        }
        val finished = try {
            process.waitFor(AM_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroy()
            throw RpcException(ErrorCode.INTERNAL, "interrupted while opening $component", failure)
        }
        if (!finished) {
            process.destroy()
            throw RpcException(
                ErrorCode.TIMEOUT,
                "am did not open $component in ${AM_TIMEOUT_SECONDS}s",
            )
        }
        val output = try {
            process.inputStream.bufferedReader().use { it.readText() }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not read the am output for $component: ${failure.describe()}",
                failure,
            )
        }
        val exitCode = process.exitValue()
        if (exitCode != 0) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "am failed for $component: ${outputTail(output)} (exit $exitCode)",
            )
        }
    }

    private companion object {
        const val AM_TIMEOUT_SECONDS = 30L
    }
}

/** The end of `am`'s combined output, which carries the failure and comes last. */
private fun outputTail(output: String): String {
    val text = output.trim()
    return when {
        text.isEmpty() -> "(no output)"
        text.length <= MAX_OUTPUT_TAIL -> text
        else -> text.takeLast(MAX_OUTPUT_TAIL)
    }
}

private const val MAX_OUTPUT_TAIL = 1_000
