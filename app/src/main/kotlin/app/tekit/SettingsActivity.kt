package app.tekit

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import app.tekit.primary.ProductRuntime
import app.tekit.primary.bootstrap.PrimaryStartupReceipt
import app.tekit.protocol.Endpoints
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.TekitApp
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Primary Activity. It only hosts the Compose shell; every product decision lives in
 * [ProductRuntime] and its owners. The management gate checks access before the shell is created.
 *
 * The bootstrap starts it explicitly with the installer appConfig; the launcher entry
 * [MainActivity] opens it for the Primary.
 */
class SettingsActivity : ManagementGatedActivity() {
    private var startupRequest by mutableStateOf<String?>(null)

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val tekit = application as TekitApplication
        enableEdgeToEdge()
        val runtime = tekit.primaryRuntime
        acceptInstallerIntent(intent, runtime)
        setContent {
            TekitTheme {
                TekitApp(runtime)
                val request = startupRequest
                LaunchedEffect(request) {
                    if (request != null) acknowledgeStartup(request, runtime)
                }
            }
        }
    }

    override fun onProductNewIntent(intent: Intent) {
        acceptInstallerIntent(intent, (application as TekitApplication).primaryRuntime)
    }

    private fun acceptInstallerIntent(intent: Intent?, runtime: ProductRuntime) {
        // The installer hands the opaque appConfig over as an intent extra. Applying it here, before
        // the content is composed, lets the first frame use the new config; a missing extra or an
        // already applied one is a no-op.
        val installerConfig = intent?.getStringExtra(Endpoints.EXTRA_INSTALLER_APP_CONFIG)
        if (!installerConfig.isNullOrEmpty()) {
            runtime.applyInstallerConfig(installerConfig)
        }
        startupRequest = intent?.getStringExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST)?.takeIf {
            PrimaryStartupReceipt.matches(it, currentUserId(), BuildConfig.VERSION_CODE)
        }
    }

    private suspend fun acknowledgeStartup(request: String, runtime: ProductRuntime) {
        withTimeoutOrNull(Endpoints.PRIMARY_STARTUP_TIMEOUT_MS) {
            while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                !hasWindowFocus() || !runtime.configLoaded || !UnlockState.isUserUnlocked(this@SettingsActivity)
            ) {
                delay(100)
            }
            if (request == startupRequest && checkManagementAccess()) {
                PrimaryStartupReceipt.publish(request, SystemClock.elapsedRealtime())
            }
        }
    }
}
