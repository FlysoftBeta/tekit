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
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.ui.AccessibilityHealth
import app.tekit.ui.DetailRow
import app.tekit.ui.Hint
import app.tekit.ui.LinkItem
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.PageContent
import app.tekit.ui.PageTopBar
import app.tekit.ui.SectionRow
import app.tekit.ui.SettingsSection
import app.tekit.ui.TekitTheme
import app.tekit.ui.connectionStatusLabel
import app.tekit.ui.readAccessibilityHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProfileStatusSharingActivity : ManagementGatedActivity() {
    override val requiredRole: RuntimeRole? get() = null
    private val app get() = application as TekitApplication
    private val primary get() = app.role == RuntimeRole.PRIMARY
    private val primarySharing get() = app.primaryRuntime.statusSharing
    private val companionRuntime get() = checkNotNull(app.companionRuntime)
    private val connectCompanion get() = intent.getBooleanExtra(EXTRA_CONNECT_COMPANION, false)
    private val connection: PrimaryConnectionViewModel by viewModels {
        viewModelFactory {
            initializer {
                val sharing = primarySharing
                PrimaryConnectionViewModel(
                    prepare = sharing::prepareAuthorization,
                    isSharing = { sharing.view() == PrimarySharingView.Shared },
                    finishAuthorization = sharing::finishAuthorization,
                )
            }
        }
    }
    private var refresh: Job? = null
    private var revocation: Job? = null
    private var companionStatus by mutableStateOf<CompanionStatusView>(CompanionStatusView.Unavailable)
    private var primaryStatus by mutableStateOf(PrimarySharingView.Unavailable)
    private var mutating by mutableStateOf(false)
    private var foreground = false

    override fun onProductCreate(savedInstanceState: Bundle?) {
        if (primary) {
            connection.restore(
                requestCode = savedInstanceState?.getInt(PAIRING_REQUEST_CODE) ?: 0,
                token = savedInstanceState?.getString(PAIRING_TOKEN),
                closeWithoutReceipt = connectCompanion && savedInstanceState != null,
                deadlineMs = savedInstanceState?.getLong(PAIRING_DEADLINE, Long.MIN_VALUE) ?: Long.MIN_VALUE,
            )
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    connection.state.collect { observeConnection(it) }
                }
            }
        }
        if (connectCompanion) {
            if (!primary || connection.state.value == PrimaryConnectionState.Closed) finish()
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
        if (primary) connection.expireIfDue()
        if (connectCompanion) {
            beginConnection()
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
        if (primary) {
            val waiting = connection.state.value as? PrimaryConnectionState.Waiting
            outState.putInt(PAIRING_REQUEST_CODE, connection.lastRequestCode)
            if (waiting != null) {
                outState.putString(PAIRING_TOKEN, waiting.receipt.token)
                outState.putLong(PAIRING_DEADLINE, waiting.deadlineMs)
            }
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (primary && checkManagementAccess()) {
            connection.receiveResult(requestCode, resultCode == Activity.RESULT_OK)
        }
    }

    override fun onProductAccessLost() {
        foreground = false
        stopRefresh()
        revocation?.cancel()
        if (primary) connection.close()
    }

    private fun stopRefresh() {
        refresh?.cancel()
        refresh = null
        companionStatus = CompanionStatusView.Unavailable
        primaryStatus = PrimarySharingView.Unavailable
    }

    private fun startRefresh() {
        stopRefresh()
        if (!foreground || mutating || !checkManagementAccess()) return
        refresh = lifecycleScope.launch {
            if (primary) {
                while (foreground && checkManagementAccess()) {
                    val receipt = connection.receipt
                    val next = withContext(Dispatchers.IO) { primarySharing.view() }
                    if (!checkManagementAccess()) break
                    primaryStatus = next
                    if (next == PrimarySharingView.Inactive && receipt != null) {
                        connection.receiveResult(receipt.requestCode, accepted = false)
                    }
                    delay(REFRESH_MS)
                }
            } else {
                companionRuntime.livePrimaryPreferences.collectLatest { preferences ->
                    if (preferences == null && companionStatus is CompanionStatusView.Ready) {
                        companionStatus = CompanionStatusView.Unavailable
                    }
                    while (foreground) {
                        val next = withContext(Dispatchers.IO) { companionRuntime.statusSharing.liveView(preferences) }
                        if (!checkManagementAccess()) break
                        companionStatus = next
                        // Local profile availability can change while the synchronized values stay the same.
                        if (next != CompanionStatusView.Unavailable) break
                        delay(REFRESH_MS)
                    }
                }
            }
        }
    }

    @Composable
    private fun SharingControls() {
        val connectionState by connection.state.collectAsState()
        SettingsSection(stringResource(R.string.status_sharing_outgoing)) {
            SectionRow { Hint(stringResource(R.string.status_sharing_explanation)) }
            SectionRow { Hint(stringResource(primaryStatus.connectionStatusLabel)) }
            when (primaryStatus) {
                PrimarySharingView.Inactive -> LinkItem(
                    title = stringResource(R.string.status_sharing_pair_action),
                    enabled = !mutating && connectionState == PrimaryConnectionState.Idle,
                    onClick = ::beginConnection,
                )
                PrimarySharingView.Pending, PrimarySharingView.Shared, PrimarySharingView.Unavailable -> {
                    DisconnectAction(enabled = connectionState.canDisconnect) { disconnect(primarySharing::revoke) }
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
            if (status != CompanionStatusView.Unpaired) DisconnectAction { disconnect(companionRuntime.statusSharing::revoke) }
        }
        if (status is CompanionStatusView.Ready) {
            // Android can drop the local service binding without a Primary preference change.
            val health by produceState(AccessibilityHealth.UNAVAILABLE) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    while (true) {
                        value = withContext(Dispatchers.IO) { readAccessibilityHealth(applicationContext) }
                        delay(REFRESH_MS)
                    }
                }
            }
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
            companionRuntime.liveConnection() == null || !checkManagementAccess()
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
    private fun DisconnectAction(enabled: Boolean = true, onClick: () -> Unit) {
        LinkItem(
            title = stringResource(R.string.status_sharing_revoke),
            enabled = enabled && !mutating,
            destructive = true,
            onClick = onClick,
        )
    }

    private fun beginConnection() {
        if (!foreground || mutating || !checkManagementAccess()) return
        connection.begin(allowExistingConnection = connectCompanion)
    }

    private fun observeConnection(state: PrimaryConnectionState) {
        if (state !is PrimaryConnectionState.Ready && state !is PrimaryConnectionState.Completed) return
        if (!foreground || isChangingConfigurations || !checkManagementAccess()) return
        when (state) {
            is PrimaryConnectionState.Ready -> connection.launch(state) { intent, requestCode ->
                @Suppress("DEPRECATION")
                startActivityForResult(intent, requestCode)
            }
            is PrimaryConnectionState.Completed -> {
                if (!connection.consume(state, close = connectCompanion)) return
                when (state.outcome) {
                    PrimaryConnectionOutcome.Shared -> if (connectCompanion) setResult(Activity.RESULT_OK)
                    PrimaryConnectionOutcome.LaunchFailed -> showConnectionFailure()
                    PrimaryConnectionOutcome.Unverified, PrimaryConnectionOutcome.Expired ->
                        if (connectCompanion) showConnectionFailure()
                    PrimaryConnectionOutcome.Cancelled -> Unit
                }
                if (connectCompanion) finish()
            }
        }
    }

    private fun showConnectionFailure() {
        Toast.makeText(this, R.string.status_sharing_pair_failed, Toast.LENGTH_LONG).show()
    }

    private val PrimaryConnectionState.canDisconnect
        get() = this == PrimaryConnectionState.Idle || this is PrimaryConnectionState.Waiting

    private fun disconnect(revokeGrant: () -> Boolean) {
        if (mutating || !checkManagementAccess()) return
        if (primary && !connection.state.value.canDisconnect) return
        val receipt = if (primary) connection.receipt else null
        mutating = true
        stopRefresh()
        revocation = lifecycleScope.launch {
            val revoked = withContext(Dispatchers.IO) { revokeGrant() }
            mutating = false
            if (!checkManagementAccess()) return@launch
            if (revoked && receipt != null) connection.receiveResult(receipt.requestCode, accepted = false)
            if (!revoked) Toast.makeText(this@ProfileStatusSharingActivity, R.string.status_sharing_revoke_failed, Toast.LENGTH_LONG).show()
            startRefresh()
        }
    }

    companion object {
        private const val PAIRING_REQUEST_CODE = "statusSharingRequestCode"
        private const val PAIRING_TOKEN = "statusSharingPairingToken"
        private const val PAIRING_DEADLINE = "statusSharingPairingDeadline"
        private const val REFRESH_MS = 1_000L

        internal fun intent(context: Context): Intent = Intent(context, ProfileStatusSharingActivity::class.java)

        internal fun connectCompanionIntent(context: Context): Intent =
            intent(context).putExtra(EXTRA_CONNECT_COMPANION, true)
    }
}
