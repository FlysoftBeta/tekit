package app.tekit.daemon.mdm

import android.util.Log
import app.tekit.daemon.AppSession
import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

/**
 * The startup steps every daemon entrypoint runs once the App has attached: assert tekit's own MDM
 * row and install whitelist when the Primary session is the main user, then measure the display
 * baseline the density trials are restored to.
 *
 * The `boot` and `daemon` entrypoints (including the one the restart path spawns) run exactly these
 * steps, so re-activation and self-update keep the self registration that mdmservice requires for
 * the main user. Both steps are idempotent: a baseline already recorded by this process is not
 * measured again, and a failed step is recorded in `DaemonRuntime.lastError` and logcat without
 * failing the attach, so the App still gets a working RPC surface.
 *
 * The display baseline belongs to the main user's display. A daemon targeting the main user
 * measures it at startup; a daemon targeting another user measures it on the first display baseline
 * request that asks for a measurement. Device policy is not applied here: the App pushes
 * `system.policy` after attaching, and the ensure engine owns that.
 */
internal class BootCoordinator(private val runtime: DaemonRuntime) {
    fun onAppAttached(session: AppSession) {
        runtime.scope.launch {
            if (session.userId == Endpoints.USER_ID) {
                registerSelf(session)
            }
            if (runtime.targetUserId == Endpoints.USER_ID) {
                measureDisplayBaseline()
            }
        }
    }

    private fun registerSelf(session: AppSession) {
        try {
            val row = SelfRegistration.ensure(
                session,
                runtime.mdmCatalog,
                runtime.settings,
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
        if (runtime.displayBaseline != null) {
            return
        }
        try {
            val density = runtime.display.baseline()
            runtime.recordDisplayBaseline(density)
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
