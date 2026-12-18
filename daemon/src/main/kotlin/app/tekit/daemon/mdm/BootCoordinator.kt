package app.tekit.daemon.mdm

import android.util.Log
import app.tekit.daemon.CallerRole
import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.describe
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

/** The main-scope boot steps a session attach can trigger. */
internal enum class BootStep {
    DISPLAY_BASELINE,
}

/**
 * The boot steps that a session attach owns. The managed Primary attach triggers none; the main
 * user's display baseline belongs to the main Companion session.
 */
internal fun bootSteps(role: CallerRole): Set<BootStep> = when (role) {
    CallerRole.PRIMARY -> emptySet()
    CallerRole.COMPANION -> setOf(BootStep.DISPLAY_BASELINE)
}

/**
 * Runs the main-scope startup steps when the main Companion attaches: measures the main display
 * baseline the density trials are restored to. The self MDM row is a separate daemon row write; it
 * is not tied to a Companion session and is not written here.
 *
 * The step is idempotent: a baseline already recorded by this process is not measured again, and a
 * failed step is recorded in `DaemonRuntime.lastError` and logcat without failing the attach, so
 * the App still gets a working RPC surface. Device policy is not applied here: the Primary pushes
 * `system.policy` after attaching, and the main ensure engine owns that.
 */
internal class BootCoordinator(private val runtime: DaemonRuntime) {
    fun onCompanionAttached() {
        val steps = bootSteps(CallerRole.COMPANION)
        runtime.scope.launch {
            if (BootStep.DISPLAY_BASELINE in steps) {
                measureDisplayBaseline()
            }
        }
    }

    private fun measureDisplayBaseline() {
        // Reattaching must not re-measure: when getInitialDisplayDensity is unavailable, the
        // fallback reads the base density, which may already be a trial's override.
        if (runtime.mainScope.baseline != null) {
            return
        }
        try {
            val density = runtime.mainScope.display.baseline()
            runtime.mainScope.recordBaseline(density)
            Log.i(TAG, "display baseline is $density dpi")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            fail("display baseline", failure)
        }
    }

    private fun fail(step: String, failure: Throwable) {
        runtime.recordError("$step: ${failure.describe()}")
        Log.e(TAG, "boot $step failed: ${failure.describe()}", failure)
    }

    private companion object {
        const val TAG = "tekit-daemon-boot"
    }
}
