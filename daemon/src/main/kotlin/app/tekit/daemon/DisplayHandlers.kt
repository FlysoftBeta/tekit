package app.tekit.daemon

import app.tekit.daemon.system.requirePositiveDensity
import app.tekit.protocol.DisplayBaseline
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.DisplayTrial
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * The density surface the App drives: measure the device baseline once, try a density with a
 * ten-second rollback, then confirm or cancel that trial.
 *
 * [app.tekit.daemon.system.DisplayDensity] owns the override and its timer. This class only enforces
 * the App-facing rules: the App must be attached, the measured baseline is recorded so later calls
 * return it instead of measuring again, and a trial density must be positive.
 *
 * [DisplayRouter] selects the display the target addresses: the target display when the daemon
 * targets the main user, and the main-user display when it targets another user.
 */
internal class DisplayHandlers(private val runtime: DaemonRuntime) {
    private val displays = DisplayRouter(
        target = runtime.display,
        main = runtime.mainDisplay,
        targetUserId = runtime.targetUserId,
        recordedBaseline = { runtime.displayBaseline },
        recordBaseline = runtime::recordDisplayBaseline,
    )

    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.DisplayBaseline) { params -> baseline(params) }
        on(Methods.DisplayTry) { params -> trial(params) }
        on(Methods.DisplayConfirm) {
            requireAttached()
            displays.confirm()
        }
        on(Methods.DisplayCancel) {
            requireAttached()
            displays.cancel()
        }
    }

    /**
     * Returns the density measured at startup. When the startup path could not measure it,
     * [DisplayBaselineParams.measure] lets the App request a measurement now; it is recorded, so no
     * later call measures the device again.
     */
    private fun baseline(params: DisplayBaselineParams): DisplayBaseline {
        requireAttached()
        return DisplayBaseline(displays.baseline(params.measure))
    }

    /** Starts a trial and returns the density the ten-second timer restores if it is not confirmed. */
    private fun trial(params: DisplayDensityParams): DisplayTrial {
        requireAttached()
        requirePositiveDensity(params.density)
        return DisplayTrial(displays.tryDensity(params.density))
    }

    /** The display service does not need the App, but this API is App-facing. */
    private fun requireAttached() {
        if (runtime.session == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        }
    }
}
