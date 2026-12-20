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
import app.tekit.primary.ProductRuntime
import app.tekit.primary.bootstrap.PrimaryStartupReceipt
import app.tekit.protocol.Endpoints
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.TekitApp
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Primary Activity. It only hosts the Compose shell; every product decision lives in
 * [ProductRuntime] and its owners. The management gate checks access before the shell is created.
 *
 * The bootstrap starts it explicitly with the installer appConfig; the launcher entry
 * [MainActivity] opens it for the Primary.
 */
class SettingsActivity : ManagementGatedActivity() {
    private class StartupRequest(val token: String, val deadline: Long)

    private var preparation: Job? = null
    private var startupRequest: StartupRequest? = null
    private var readyRequest by mutableStateOf<StartupRequest?>(null)
    private var settingsReady by mutableStateOf(false)
    private var preparationError by mutableStateOf<String?>(null)

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val tekit = application as TekitApplication
        enableEdgeToEdge()
        val runtime = tekit.primaryRuntime
        acceptInstallerIntent(intent, runtime, savedInstanceState)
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
        acceptInstallerIntent(intent, (application as TekitApplication).primaryRuntime)
    }

    override fun onProductAccessLost() {
        preparation?.cancel()
        readyRequest = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        startupRequest?.let {
            outState.putString(STATE_STARTUP_TOKEN, it.token)
            outState.putLong(STATE_STARTUP_DEADLINE, it.deadline)
        }
    }

    private fun acceptInstallerIntent(intent: Intent?, runtime: ProductRuntime, saved: Bundle? = null) {
        preparation?.cancel()
        readyRequest = null
        preparationError = null
        val installerConfig = intent?.getStringExtra(Endpoints.EXTRA_INSTALLER_APP_CONFIG)
        val request = intent?.getStringExtra(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST)?.takeIf {
            PrimaryStartupReceipt.matches(it, currentUserId(), BuildConfig.VERSION_CODE)
        }?.let { token ->
            val deadline = if (saved != null && saved.getString(STATE_STARTUP_TOKEN) == token) {
                saved.getLong(STATE_STARTUP_DEADLINE)
            } else {
                SystemClock.elapsedRealtime() + Endpoints.PRIMARY_STARTUP_TIMEOUT_MS
            }
            StartupRequest(token, deadline)
        }
        startupRequest = request
        preparation = lifecycleScope.launch {
            val error = runtime.prepareSettings(installerConfig)
            if (error != null) {
                preparationError = error
                return@launch
            }
            settingsReady = true
            readyRequest = request
        }
    }

    private suspend fun acknowledgeStartup(request: StartupRequest) {
        withTimeoutOrNull(request.deadline - SystemClock.elapsedRealtime()) {
            while (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                !hasWindowFocus() || !UnlockState.isUserUnlocked(this@SettingsActivity)
            ) {
                delay(100)
            }
            if (readyRequest === request && checkManagementAccess()) {
                val now = SystemClock.elapsedRealtime()
                if (now < request.deadline) PrimaryStartupReceipt.publish(request.token, now)
            }
        }
    }

    private companion object {
        const val STATE_STARTUP_TOKEN = "startupToken"
        const val STATE_STARTUP_DEADLINE = "startupDeadline"
    }
}
