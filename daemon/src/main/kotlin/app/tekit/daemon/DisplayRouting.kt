package app.tekit.daemon

import app.tekit.daemon.system.DisplayControl
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Which display a density request addresses. */
internal enum class DisplayScope {
    /** The display density owner for the daemon target user. */
    TARGET,

    /** The display density owner for the main user. */
    MAIN,
}

/** The display scope a daemon targeting [targetUserId] uses for density requests. */
internal fun displayScope(targetUserId: Int): DisplayScope =
    if (targetUserId == Endpoints.USER_ID) DisplayScope.TARGET else DisplayScope.MAIN

/**
 * Routes the display RPC surface to the density owner it addresses. A daemon targeting the main user
 * drives the target display; a daemon targeting another user drives the main-user display, so the
 * Managed Primary's display controls reach the main user's display.
 *
 * The baseline of the main user's display is the one recorded by [recordBaseline]; [baseline]
 * returns a recorded value without measuring the display again.
 */
internal class DisplayRouter(
    private val target: DisplayControl,
    private val main: DisplayControl,
    private val targetUserId: Int,
    private val recordedBaseline: () -> Int?,
    private val recordBaseline: (Int) -> Unit,
) {
    internal val scope: DisplayScope
        get() = displayScope(targetUserId)

    internal val display: DisplayControl
        get() = when (scope) {
            DisplayScope.TARGET -> target
            DisplayScope.MAIN -> main
        }

    /**
     * Returns the recorded baseline. When none is recorded and [measure] is true, measures the
     * selected display and records the result; without a recorded baseline and without [measure]
     * the baseline is not available.
     */
    fun baseline(measure: Boolean): Int {
        recordedBaseline()?.let { return it }
        if (!measure) {
            throw RpcException(ErrorCode.NOT_FOUND, "the display baseline has not been measured")
        }
        val density = display.baseline()
        recordBaseline(density)
        return density
    }

    fun tryDensity(density: Int): Int = display.tryDensity(density)

    fun confirm() = display.confirm()

    fun cancel() = display.cancel()
}
