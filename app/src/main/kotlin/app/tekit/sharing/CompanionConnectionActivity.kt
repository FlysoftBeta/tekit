package app.tekit.sharing

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.ui.AccessibilityHealth
import app.tekit.ui.DetailRow
import app.tekit.ui.Hint
import app.tekit.ui.LinkItem
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.SectionRow
import app.tekit.ui.SettingsSection
import app.tekit.ui.readAccessibilityHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CompanionConnectionActivity : ManagementGatedActivity() {
    override val requiredRole get() = RuntimeRole.COMPANION

    private val runtime get() = checkNotNull((application as TekitApplication).companionRuntime)
    private var refresh: Job? = null
    private var revocation: Job? = null
    private var status by mutableStateOf<CompanionStatusView>(CompanionStatusView.Unavailable)
    private var accessibilityHealth by mutableStateOf(AccessibilityHealth.UNAVAILABLE)
    private var mutating by mutableStateOf(false)
    private var foreground = false

    override fun onProductCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setConnectionContent { SharedPreferencesView() }
    }

    override fun onProductResume() {
        foreground = true
        startRefresh()
    }

    override fun onPause() {
        foreground = false
        stopRefresh()
        super.onPause()
    }

    override fun onProductAccessLost() {
        foreground = false
        stopRefresh()
        revocation?.cancel()
    }

    private fun stopRefresh() {
        refresh?.cancel()
        refresh = null
        status = CompanionStatusView.Unavailable
        accessibilityHealth = AccessibilityHealth.UNAVAILABLE
    }

    private fun startRefresh() {
        stopRefresh()
        if (!foreground || mutating || !checkManagementAccess()) return
        refresh = lifecycleScope.launch {
            runtime.livePrimaryPreferences.collectLatest { preferences ->
                // The values wake the page. The view comes from the authorized connection.
                if (preferences == null && status is CompanionStatusView.Ready) {
                    status = CompanionStatusView.Unavailable
                }
                while (foreground) {
                    val (next, health) = withContext(Dispatchers.IO) {
                        val next = runtime.statusSharing.liveView()
                        val health = if (next is CompanionStatusView.Ready) {
                            readAccessibilityHealth(applicationContext)
                        } else {
                            AccessibilityHealth.UNAVAILABLE
                        }
                        next to health
                    }
                    if (!checkManagementAccess()) break
                    status = if (next is CompanionStatusView.Ready && !next.connection.isLive()) {
                        CompanionStatusView.Unavailable
                    } else {
                        next
                    }
                    accessibilityHealth = health
                    // Local grant and service availability can change between sync replies.
                    delay(REFRESH_MS)
                }
            }
        }
    }

    @Composable
    private fun SharedPreferencesView() {
        val current = status
        SettingsSection(stringResource(R.string.status_sharing_incoming)) {
            when (current) {
                CompanionStatusView.Unpaired -> SectionRow {
                    Hint(stringResource(R.string.status_sharing_pair_instructions))
                }
                CompanionStatusView.Unavailable -> SectionRow {
                    Hint(stringResource(R.string.status_sharing_unavailable))
                }
                is CompanionStatusView.Ready -> {
                    SectionRow { Hint(stringResource(R.string.status_sharing_saved_explanation)) }
                    DetailRow(
                        stringResource(R.string.status_sharing_auto_activation),
                        preferenceLabel(current.preferences.autoActivation),
                    )
                    DetailRow(
                        stringResource(R.string.status_sharing_vpn_switch),
                        preferenceLabel(current.preferences.vpnWanted),
                    )
                }
            }
            if (current != CompanionStatusView.Unpaired) {
                ConnectionDisconnectAction(enabled = !mutating, onClick = ::disconnect)
            }
        }
        if (current is CompanionStatusView.Ready) {
            SettingsSection(stringResource(R.string.accessibility_health_section)) {
                DetailRow(stringResource(R.string.accessibility_health_service), stringResource(accessibilityHealth.label))
                if (accessibilityHealth != AccessibilityHealth.CONNECTED) {
                    LinkItem(
                        title = stringResource(R.string.accessibility_health_open_settings),
                        onClick = { openAccessibilitySettings(current) },
                    )
                }
            }
        }
    }

    private fun openAccessibilitySettings(visible: CompanionStatusView.Ready) {
        if (!foreground || status !== visible) return
        val connection = visible.connection
        lifecycleScope.launch {
            if (!withContext(Dispatchers.IO) { connection.hasCurrentGrant() }) return@launch
            if (!foreground || status !== visible || !connection.isLive() || !checkManagementAccess()) return@launch
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (failure: RuntimeException) {
                Log.w("CompanionConnection", "Could not open Android Accessibility settings", failure)
                Toast.makeText(
                    this@CompanionConnectionActivity, R.string.accessibility_health_open_failed, Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    @Composable
    private fun preferenceLabel(enabled: Boolean): String = stringResource(
        if (enabled) R.string.status_sharing_preference_on else R.string.status_sharing_preference_off,
    )

    private fun disconnect() {
        if (mutating || !checkManagementAccess()) return
        mutating = true
        stopRefresh()
        revocation = lifecycleScope.launch {
            val revoked = withContext(Dispatchers.IO) { runtime.statusSharing.revoke() }
            mutating = false
            if (!checkManagementAccess()) return@launch
            if (!revoked) {
                Toast.makeText(
                    this@CompanionConnectionActivity,
                    R.string.status_sharing_revoke_failed,
                    Toast.LENGTH_LONG,
                ).show()
            }
            startRefresh()
        }
    }

    companion object {
        private const val REFRESH_MS = 1_000L

        internal fun intent(context: Context): Intent = Intent(context, CompanionConnectionActivity::class.java)
    }
}
