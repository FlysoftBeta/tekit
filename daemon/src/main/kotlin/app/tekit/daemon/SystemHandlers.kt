package app.tekit.daemon

import android.os.PowerManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.describe
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The system actions that have no service call the daemon can make itself: starting an activity and
 * rebooting.
 *
 * A process without an ActivityManager ProcessRecord cannot start an activity itself, so
 * `system.startActivity` runs `/system/bin/am start -W` and maps its exit code and output; this is
 * the daemon's only `am` use. `system.reboot` goes through the system Context's PowerManager, which
 * uid 1000 may call because it holds REBOOT. Both are App-facing; the server has authenticated the
 * caller against the App session before dispatch, so the handlers do not consult it themselves.
 */
internal class SystemHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemStartActivity) { params -> startActivity(params) }
        on(Methods.SystemReboot) { reboot() }
    }

    /**
     * Starts [StartActivityParams.component] as uid 1000 and waits for `am -W` to report that it is
     * in the foreground. A nonzero exit carries the tail of the combined output, which names the
     * failure (`Error: Activity class ... does not exist`, a security exception, ...).
     */
    private fun startActivity(params: StartActivityParams) {
        val component = requireActivityComponent(params.component)
        val process = try {
            ProcessBuilder(startActivityArguments(component, runtime.targetUserId))
                .redirectErrorStream(true)
                .start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not run $AM: ${failure.describe()}", failure)
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "not allowed to run $AM: ${failure.describe()}",
                failure,
            )
        }
        val finished = try {
            process.waitFor(AM_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroy()
            throw RpcException(ErrorCode.INTERNAL, "interrupted while starting $component", failure)
        }
        if (!finished) {
            process.destroy()
            throw RpcException(
                ErrorCode.TIMEOUT,
                "am did not start $component in ${AM_TIMEOUT_SECONDS}s",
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

    /**
     * Reboots the device. The reply may never leave the daemon because the process dies with the
     * system; the App treats a lost reply after this call the same as the reply.
     */
    private fun reboot() {
        val power = runtime.system.getSystemService(PowerManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "the system PowerManager is not available")
        try {
            power.reboot(null)
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "system.reboot was denied: ${failure.describe()}",
                failure,
            )
        } catch (failure: UnsupportedOperationException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "system.reboot is not supported: ${failure.describe()}",
                failure,
            )
        }
    }

    private companion object {
        const val AM_TIMEOUT_SECONDS = 30L
    }
}

private const val AM = "/system/bin/am"

/**
 * The `am start -W` argv for one activity in [userId]. The component has already passed
 * [requireActivityComponent], so every element stays a single argv element.
 */
internal fun startActivityArguments(component: String, userId: Int): List<String> =
    listOf(AM, "start", "-W", "-n", component, "--user", userId.toString())

/**
 * The flattened `package/activity` pair `am -n` accepts. The component travels as one argv element,
 * so it must have exactly one separator, a non-empty package and activity, and no whitespace that
 * `am` would otherwise split on.
 */
internal fun requireActivityComponent(component: String): String {
    val parts = component.split('/')
    val valid = component.isNotBlank() &&
        parts.size == 2 &&
        parts[0].isNotBlank() &&
        parts[1].isNotBlank() &&
        component.none { it.isWhitespace() }
    if (!valid) {
        throw RpcException(
            ErrorCode.BAD_REQUEST,
            "invalid activity component '$component': expected package/activity",
        )
    }
    return component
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
