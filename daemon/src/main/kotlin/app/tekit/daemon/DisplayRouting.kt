package app.tekit.daemon

import app.tekit.daemon.system.DisplayControl
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Routes Main User display operations and retains the first successful baseline measurement. */
internal class DisplayRouter(
    private val display: DisplayControl,
) {
    private val baselineLock = Any()
    private var recordedBaseline: Int? = null

    /**
     * Returns the recorded baseline. An absent baseline can be measured with [measure] or returns
     * `NOT_FOUND`. Measurements are serialized so Companion attach and RPC requests share one value.
     */
    fun baseline(measure: Boolean): Int = synchronized(baselineLock) {
        recordedBaseline?.let { return@synchronized it }
        if (!measure) {
            throw RpcException(ErrorCode.NOT_FOUND, "the display baseline has not been measured")
        }
        display.baseline().also { recordedBaseline = it }
    }

    fun tryDensity(density: Int): Int = display.tryDensity(density)

    fun confirm() = display.confirm()

    fun cancel() = display.cancel()
}
