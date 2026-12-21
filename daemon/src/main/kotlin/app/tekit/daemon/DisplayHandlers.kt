package app.tekit.daemon

import app.tekit.daemon.system.requirePositiveDensity
import app.tekit.protocol.DisplayBaseline
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.DisplayTrial
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods

/**
 * The density surface Primary drives: measure the device baseline once, try a density with a
 * ten-second rollback, then confirm or cancel that trial.
 *
 * All calls require an attached Primary. [DisplayRouter] owns the measured Main User baseline.
 * [app.tekit.daemon.system.DisplayDensity] owns the override and its timer.
 */
internal class DisplayHandlers(private val runtime: DaemonRuntime) {
    private val display = runtime.mainScope.display

    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.DisplayBaseline) { params -> baseline(params) }
        on(Methods.DisplayTry) { params -> trial(params) }
        on(Methods.DisplayConfirm) {
            runtime.requirePrimaryBinding()
            display.confirm()
        }
        on(Methods.DisplayCancel) {
            runtime.requirePrimaryBinding()
            display.cancel()
        }
    }

    private fun baseline(params: DisplayBaselineParams): DisplayBaseline {
        runtime.requirePrimaryBinding()
        return DisplayBaseline(display.baseline(params.measure))
    }

    /** Starts a trial and returns the density the ten-second timer restores if it is not confirmed. */
    private fun trial(params: DisplayDensityParams): DisplayTrial {
        runtime.requirePrimaryBinding()
        requirePositiveDensity(params.density)
        return DisplayTrial(display.tryDensity(params.density))
    }
}
