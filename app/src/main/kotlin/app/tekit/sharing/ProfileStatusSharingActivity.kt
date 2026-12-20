package app.tekit.sharing

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import app.tekit.R
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints
import app.tekit.ui.AccessibilityHealth
import app.tekit.ui.DetailRow
import app.tekit.ui.Hint
import app.tekit.ui.LinkItem
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.PageContent
import app.tekit.ui.PageTopBar
import app.tekit.ui.ProductUiEntry
import app.tekit.ui.SectionRow
import app.tekit.ui.SettingsSection
import app.tekit.ui.TekitTheme
import app.tekit.ui.connectionStatusLabel
import app.tekit.ui.readAccessibilityHealth
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProfileStatusSharingActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.STATUS_SHARING
    private val primarySharing by lazy { PrimaryStatusSharing(applicationContext) }
    private val companionSharing by lazy { CompanionStatusSharing(applicationContext) }
    private val primary = currentUserId() != Endpoints.USER_ID
    private val connectCompanion get() = intent.getBooleanExtra(EXTRA_CONNECT_COMPANION, false)
    private var refresh: Job? = null
    private var revocation: Job? = null
    private var companionStatus by mutableStateOf<CompanionStatusView>(CompanionStatusView.Unavailable)
    private var accessibilityHealth by mutableStateOf(AccessibilityHealth.UNAVAILABLE)
    private var primaryStatus by mutableStateOf(PrimarySharingView.Unavailable)
    private var mutating by mutableStateOf(false)
    private var foreground = false
    private var pairingReceipt by mutableStateOf<StatusPairingReceipt?>(null)
    private var lastRequestCode = 0
    private var pairingPreparation: Job? = null

    override fun onProductCreate(savedInstanceState: Bundle?) {
        lastRequestCode = savedInstanceState?.getInt(PAIRING_REQUEST_CODE) ?: 0
        pairingReceipt = savedInstanceState?.getString(PAIRING_TOKEN)?.let {
            StatusPairingReceipt(lastRequestCode, it)
        }
        if (connectCompanion) {
            // Restore an outstanding Android request. An interrupted preparation ends the action.
            if (!primary || (savedInstanceState != null && pairingReceipt == null)) finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                Scaffold(topBar = {
                    PageTopBar(title = R.string.status_sharing_title, onBack = ::finish)
                }) { insets ->
                    Box(Modifier.padding(insets)) {
                        PageContent {
                            if (primary) SharingControls() else SharedPreferencesView()
                        }
                    }
                }
            }
        }
    }

    override fun onProductResume() {
        foreground = true
        if (connectCompanion) {
            if (pairingPreparation == null && pairingReceipt == null) beginConnection()
        } else {
            startRefresh()
        }
    }

    override fun onPause() {
        foreground = false
        stopRefresh()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(PAIRING_REQUEST_CODE, lastRequestCode)
        outState.putString(PAIRING_TOKEN, pairingReceipt?.token)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val token = pairingReceipt?.tokenFor(requestCode) ?: return
        pairingReceipt = null
        if (connectCompanion && resultCode == Activity.RESULT_OK && checkManagementAccess()) {
            pairingPreparation = lifecycleScope.launch {
                val shared = withContext(NonCancellable + Dispatchers.IO) {
                    primarySharing.finishAuthorization(token)
                    primarySharing.view() == PrimarySharingView.Shared
                }
                lifecycle.withResumed { finishConnection(shared) }
            }
        } else {
            finishPairing(token)
            if (connectCompanion) finish()
        }
    }

    override fun onProductAccessLost() {
        foreground = false
        stopRefresh()
        revocation?.cancel()
        pairingPreparation?.cancel()
        pairingReceipt?.token?.let(::finishPairing)
        pairingReceipt = null
    }

    private fun stopRefresh() {
        refresh?.cancel()
        refresh = null
        companionStatus = CompanionStatusView.Unavailable
        accessibilityHealth = AccessibilityHealth.UNAVAILABLE
        primaryStatus = PrimarySharingView.Unavailable
    }

    private fun startRefresh() {
        stopRefresh()
        if (!foreground || mutating || !checkManagementAccess()) return
        refresh = lifecycleScope.launch {
            if (primary) {
                while (foreground && checkManagementAccess()) {
                    val next = withContext(Dispatchers.IO) { primarySharing.view() }
                    if (!checkManagementAccess()) break
                    primaryStatus = next
                    if (next == PrimarySharingView.Inactive) pairingReceipt = null
                    delay(REFRESH_MS)
                }
            } else {
                livePrimaryPreferences.collectLatest { preferences ->
                    if (preferences == null && companionStatus is CompanionStatusView.Ready) {
                        companionStatus = CompanionStatusView.Unavailable
                    }
                    while (foreground) {
                        val (next, health) = withContext(Dispatchers.IO) {
                            val status = companionSharing.liveView(preferences)
                            val health = if (status is CompanionStatusView.Ready) {
                                readAccessibilityHealth(applicationContext)
                            } else {
                                AccessibilityHealth.UNAVAILABLE
                            }
                            status to health
                        }
                        if (!checkManagementAccess()) break
                        accessibilityHealth = health
                        companionStatus = next
                        // Revoking the grant can leave the live preferences at null without a new emission.
                        if (preferences != null || next != CompanionStatusView.Unavailable) break
                        delay(REFRESH_MS)
                    }
                }
            }
        }
    }

    @Composable
    private fun SharingControls() {
        SettingsSection(stringResource(R.string.status_sharing_outgoing)) {
            SectionRow { Hint(stringResource(R.string.status_sharing_explanation)) }
            SectionRow { Hint(stringResource(primaryStatus.connectionStatusLabel)) }
            when (primaryStatus) {
                PrimarySharingView.Inactive -> LinkItem(
                    title = stringResource(R.string.status_sharing_pair_action),
                    enabled = !mutating && pairingReceipt == null,
                    onClick = ::beginConnection,
                )
                PrimarySharingView.Pending, PrimarySharingView.Shared, PrimarySharingView.Unavailable -> {
                    DisconnectAction { disconnect(primarySharing::revoke) }
                }
            }
        }
    }

    @Composable
    private fun SharedPreferencesView() {
        val status = companionStatus
        SettingsSection(stringResource(R.string.status_sharing_incoming)) {
            when (status) {
                CompanionStatusView.Unpaired -> SectionRow {
                    Hint(stringResource(R.string.status_sharing_pair_instructions))
                }
                CompanionStatusView.Unavailable -> SectionRow {
                    Hint(stringResource(R.string.status_sharing_unavailable))
                }
                is CompanionStatusView.Ready -> {
                    SectionRow { Hint(stringResource(R.string.status_sharing_saved_explanation)) }
                    DetailRow(stringResource(R.string.status_sharing_auto_activation), preferenceLabel(status.preferences.autoActivation))
                    DetailRow(stringResource(R.string.status_sharing_vpn_switch), preferenceLabel(status.preferences.vpnWanted))
                }
            }
            if (status != CompanionStatusView.Unpaired) DisconnectAction { disconnect(companionSharing::revoke) }
        }
        if (status is CompanionStatusView.Ready) {
            val health = accessibilityHealth
            SettingsSection(stringResource(R.string.accessibility_health_section)) {
                DetailRow(stringResource(R.string.accessibility_health_service), stringResource(health.label))
                if (health != AccessibilityHealth.CONNECTED) {
                    LinkItem(
                        title = stringResource(R.string.accessibility_health_open_settings),
                        onClick = ::openAccessibilitySettings,
                    )
                }
            }
        }
    }

    private fun openAccessibilitySettings() {
        if (!foreground || companionStatus !is CompanionStatusView.Ready ||
            primaryPreferenceSync.liveConnection() == null || !checkManagementAccess()
        ) return
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (failure: RuntimeException) {
            Log.w("ProfileStatusSharing", "Could not open Android Accessibility settings", failure)
            Toast.makeText(this, R.string.accessibility_health_open_failed, Toast.LENGTH_LONG).show()
        }
    }

    @Composable
    private fun preferenceLabel(enabled: Boolean): String = stringResource(
        if (enabled) R.string.status_sharing_preference_on else R.string.status_sharing_preference_off,
    )

    @Composable
    private fun DisconnectAction(onClick: () -> Unit) {
        LinkItem(
            title = stringResource(R.string.status_sharing_revoke),
            enabled = !mutating,
            destructive = true,
            onClick = onClick,
        )
    }

    private fun beginConnection() {
        if (!foreground || mutating || pairingReceipt != null || !checkManagementAccess()) return
        mutating = true
        stopRefresh()
        pairingPreparation = lifecycleScope.launch {
            var prepared: StatusPairingLaunch? = null
            var launched = false
            try {
                val alreadyShared = withContext(Dispatchers.IO) {
                    prepared = primarySharing.prepareAuthorization()
                    connectCompanion && prepared == null && primarySharing.view() == PrimarySharingView.Shared
                }
                if (!foreground) {
                    if (connectCompanion) finish()
                    return@launch
                }
                if (alreadyShared) {
                    finishConnection(shared = true)
                    return@launch
                }
                if (!checkManagementAccess()) return@launch
                val pairing = prepared
                if (pairing != null) {
                    lastRequestCode = lastRequestCode % 0xffff + 1
                    pairingReceipt = StatusPairingReceipt(lastRequestCode, pairing.token)
                    try {
                        @Suppress("DEPRECATION")
                        startActivityForResult(pairing.intent, lastRequestCode)
                        launched = true
                    } catch (_: RuntimeException) {
                        pairingReceipt = null
                    }
                }
                if (!launched) {
                    if (connectCompanion) finishConnection(shared = false) else showConnectionFailure()
                }
            } finally {
                if (!launched) prepared?.let { pairing ->
                    withContext(NonCancellable + Dispatchers.IO) { primarySharing.finishAuthorization(pairing.token) }
                }
                mutating = false
                if (foreground && !connectCompanion) startRefresh()
            }
        }
    }

    private fun finishConnection(shared: Boolean) {
        if (!checkManagementAccess()) return
        if (shared) setResult(Activity.RESULT_OK) else showConnectionFailure()
        finish()
    }

    private fun showConnectionFailure() {
        Toast.makeText(this, R.string.status_sharing_pair_failed, Toast.LENGTH_LONG).show()
    }

    private fun finishPairing(token: String) {
        lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) { primarySharing.finishAuthorization(token) }
        }
    }

    private fun disconnect(revokeGrant: () -> Boolean) {
        if (mutating || !checkManagementAccess()) return
        mutating = true
        stopRefresh()
        revocation = lifecycleScope.launch {
            val revoked = withContext(Dispatchers.IO) { revokeGrant() }
            mutating = false
            if (!checkManagementAccess()) return@launch
            if (revoked) pairingReceipt = null
            if (!revoked) Toast.makeText(this@ProfileStatusSharingActivity, R.string.status_sharing_revoke_failed, Toast.LENGTH_LONG).show()
            startRefresh()
        }
    }

    companion object {
        private const val PAIRING_REQUEST_CODE = "statusSharingRequestCode"
        private const val PAIRING_TOKEN = "statusSharingPairingToken"
        private const val REFRESH_MS = 1_000L

        internal fun intent(context: Context): Intent = Intent(context, ProfileStatusSharingActivity::class.java)

        internal fun connectCompanionIntent(context: Context): Intent =
            intent(context).putExtra(EXTRA_CONNECT_COMPANION, true)
    }
}
