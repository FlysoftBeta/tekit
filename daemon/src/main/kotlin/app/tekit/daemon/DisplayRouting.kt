package app.tekit.daemon

import app.tekit.daemon.system.DisplayControl
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * Routes the display RPC surface to the main-user density owner.
 *
 * The main user is a fixed secondary scope of every daemon, so the display operations always drive
 * the main-user display. The baseline of that display is recorded once and [baseline] returns the
 * recorded value without measuring the display again.
 */
internal class DisplayRouter(
    private val display: DisplayControl,
    private val recordedBaseline: () -> Int?,
    private val recordBaseline: (Int) -> Unit,
) {
    /**
     * Returns the recorded baseline. When none is recorded and [measure] is true, measures the
     * main display and records the result; without a recorded baseline and without [measure] the
     * baseline is not available.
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
