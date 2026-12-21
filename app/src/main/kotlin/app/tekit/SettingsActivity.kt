package app.tekit

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import app.tekit.primary.PrimaryRuntime
import app.tekit.primary.bootstrap.PrimaryStartupReceipt
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PrimaryStartupRequest
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.TekitApp
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hosts the Primary's Compose shell and acknowledges Bootstrap startup requests after the
 * management gate checks access and Primary has prepared the product record.
 * [MainActivity] opens it from the launcher.
 */
class SettingsActivity : ManagementGatedActivity() {
    private var acceptedIntent: Intent? = null
    private var preparation: Job? = null
    private var startupRequest: PrimaryStartupReceipt.Request? = null
    private var readyRequest by mutableStateOf<PrimaryStartupReceipt.Request?>(null)
    private var settingsReady by mutableStateOf(false)
    private var preparationError by mutableStateOf<String?>(null)

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val tekit = application as TekitApplication
        enableEdgeToEdge()
        val runtime = tekit.primaryRuntime
        if (!acceptInstallerIntent(intent, runtime, savedInstanceState)) {
            finish()
            return
        }
        setContent {
            TekitTheme {
                if (settingsReady) {
                    TekitApp(runtime)
                    val request = readyRequest
                    LaunchedEffect(request) {
                        if (request != null) acknowledgeStartup(request)
                    }
                } else {
                    Surface(Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier.safeDrawingPadding().padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            val error = preparationError
                            if (error == null) {
                                CircularProgressIndicator()
                            } else {
                                Text(error, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onProductNewIntent(intent: Intent) {
        if (!acceptInstallerIntent(intent, (application as TekitApplication).primaryRuntime)) {
            // Keep the accepted intent available for recreation after the management gate sets the new intent.
            setIntent(acceptedIntent)
        }
    }

    override fun onProductAccessLost() {
        startupRequest?.let(PrimaryStartupReceipt::release)
        preparation?.cancel()
        readyRequest = null
    }

    override fun onDestroy() {
        startupRequest?.let(PrimaryStartupReceipt::release)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        startupRequest?.let {
            outState.putString(STATE_STARTUP_TOKEN, it.token)
            outState.putLong(STATE_STARTUP_DEADLINE, it.deadline)
        }
    }

    private fun acceptInstallerIntent(intent: Intent?, runtime: PrimaryRuntime, saved: Bundle? = null): Boolean {
        val token = if (intent?.hasExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST) == true) {
            intent.getStringExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST)?.takeIf {
                PrimaryStartupRequest.matches(it, currentUserId(), BuildConfig.PRODUCT_VERSION)
            } ?: return false
        } else {
            null
        }
        acceptedIntent = intent
        // A recreated window can acknowledge the request it saved.
        val request = token?.takeIf { saved == null || saved.getString(STATE_STARTUP_TOKEN) == it }?.let {
            PrimaryStartupReceipt.begin(it, SystemClock.elapsedRealtime(), saved?.getLong(STATE_STARTUP_DEADLINE))
        }
        startupRequest?.let(PrimaryStartupReceipt::release)
        startupRequest = request
        preparation?.cancel()
        readyRequest = null
        preparationError = null
        val installerIntent = intent?.takeIf { token != null }
        val installerConfig = installerIntent?.getStringExtra(Endpoints.EXTRA_INSTALLER_APP_CONFIG)
        val installCompanion = installerIntent?.getBooleanExtra(Endpoints.EXTRA_INSTALL_COMPANION, true) ?: true
        // A new installer request can reach an already visible Settings window.
        if (token != null) settingsReady = false
        preparation = lifecycleScope.launch {
            val error = runtime.prepareSettings(installerConfig, installCompanion)
            if (error != null && request != null) {
                PrimaryStartupReceipt.failPreparation(request, SystemClock.elapsedRealtime())
            }
            preparationError = error
            settingsReady = error == null
            if (settingsReady) readyRequest = request
        }
        return true
    }

    private suspend fun acknowledgeStartup(request: PrimaryStartupReceipt.Request) {
        withTimeoutOrNull(request.deadline - SystemClock.elapsedRealtime()) {
            while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                !hasWindowFocus() || !UnlockState.isUserUnlocked(this@SettingsActivity)
            ) {
                delay(100)
            }
            if (readyRequest === request && checkManagementAccess()) {
                PrimaryStartupReceipt.publish(request, SystemClock.elapsedRealtime())
            }
        }
    }

    private companion object {
        const val STATE_STARTUP_TOKEN = "startupToken"
        const val STATE_STARTUP_DEADLINE = "startupDeadline"
    }
}
