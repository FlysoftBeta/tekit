package app.tekit.adb

import android.os.SystemClock
import android.util.Log
import app.tekit.bridge.SprdStartupSettings
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe

/** Configures the OEM policy while bootstrap is running as the shell UID. */
internal fun configureSprdStartup() {
    if (!SprdStartupSettings.supported) return
    try {
        val settings = checkNotNull(SprdStartupSettings.connect()) { "power_ex is unavailable" }
        val rules = SprdStartupSettings.Rule.entries
        val rejected = settings.allowlistMissing(Endpoints.APP_PACKAGE)
        if (rejected.isNotEmpty()) {
            Log.w(TAG, "SPRD rejected allowlist requests: ${rejected.joinToString()}")
        }

        // The service applies accepted writes on its handler thread.
        val deadline = SystemClock.elapsedRealtime() + VERIFY_TIMEOUT_MS
        var missing = rules.filterNot { settings.isAllowlisted(Endpoints.APP_PACKAGE, it) }
        while (missing.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(VERIFY_INTERVAL_MS)
            missing = rules.filterNot { settings.isAllowlisted(Endpoints.APP_PACKAGE, it) }
        }
        if (missing.isEmpty()) {
            Log.i(TAG, "verified SPRD startup and lock-screen allowlists for ${Endpoints.APP_PACKAGE}")
        } else {
            Log.w(TAG, "settings still need attention for ${Endpoints.APP_PACKAGE}: ${missing.joinToString()}")
        }
    } catch (failure: Exception) {
        Log.w(TAG, "could not configure SPRD startup settings: ${failure.describe()}")
    } catch (failure: LinkageError) {
        Log.w(TAG, "SPRD startup settings are unavailable: ${failure.describe()}")
    }
}

private const val TAG = "tekit-adb"
private const val VERIFY_TIMEOUT_MS = 2_000L
private const val VERIFY_INTERVAL_MS = 100L
