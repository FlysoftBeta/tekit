package app.tekit.daemon.mdm

import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.CallerRole
import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.describe
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

/** The main-scope boot steps a session attach can trigger. */
internal enum class BootStep {
    SELF_REGISTRATION,
    DISPLAY_BASELINE,
}

/**
 * The boot steps that a session attach owns. The managed Primary attach triggers none: the main
 * user's self row, install whitelist and display baseline belong to the main Companion session.
 */
internal fun bootSteps(role: CallerRole): Set<BootStep> = when (role) {
    CallerRole.PRIMARY -> emptySet()
    CallerRole.COMPANION -> setOf(BootStep.SELF_REGISTRATION, BootStep.DISPLAY_BASELINE)
}

/**
 * Runs the main-scope startup steps when the main Companion attaches: asserts tekit's own MDM row
 * and install whitelist from the Companion's build metadata, then measures the main display
 * baseline the density trials are restored to.
 *
 * The steps are idempotent: a baseline already recorded by this process is not measured again, and
 * a failed step is recorded in `DaemonRuntime.lastError` and logcat without failing the attach, so
 * the App still gets a working RPC surface. The bootstrap helper establishes the initial self row
 * before the daemon runs, so the daemon does not need a Companion to exist for that initial row.
 * Device policy is not applied here: the Primary pushes `system.policy` after attaching, and the
 * main ensure engine owns that.
 */
internal class BootCoordinator(private val runtime: DaemonRuntime) {
    fun onCompanionAttached(session: AppSession) {
        val steps = bootSteps(CallerRole.COMPANION)
        runtime.scope.launch {
            if (BootStep.SELF_REGISTRATION in steps) {
                registerSelf(session)
            }
            if (BootStep.DISPLAY_BASELINE in steps) {
                measureDisplayBaseline()
            }
        }
    }

    private fun registerSelf(session: AppSession) {
        try {
            val row = SelfRegistration.ensure(
                session,
                runtime.mdmCatalog,
                runtime.mainScope.settings,
                runtime.system,
            )
            runtime.markSelfRegistered()
            Log.i(TAG, "asserted the self MDM row: ${row.packageName} ${row.versionName} (${row.versionCode})")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            fail("self registration", failure)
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
