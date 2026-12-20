package app.tekit.sharing

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.ui.Hint
import app.tekit.ui.LinkItem
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.SectionRow
import app.tekit.ui.SettingsSection
import app.tekit.ui.connectionStatusLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PrimaryConnectionActivity : ManagementGatedActivity() {
    override val requiredRole get() = RuntimeRole.PRIMARY

    private val primarySharing get() = (application as TekitApplication).primaryRuntime.statusSharing
    private val connectCompanion get() = intent.getBooleanExtra(EXTRA_CONNECT_COMPANION, false)
    private val connectionModel = viewModels<PrimaryConnectionViewModel> {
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
    private val connection by connectionModel
    private var refresh: Job? = null
    private var revocation: Job? = null
    private var status by mutableStateOf(PrimarySharingView.Unavailable)
    private var mutating by mutableStateOf(false)
    private var foreground = false

    override fun onProductCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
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
        if (connectCompanion) {
            if (connection.state.value == PrimaryConnectionState.Closed) finish()
        } else {
            setConnectionContent { SharingControls() }
        }
    }

    override fun onProductResume() {
        foreground = true
        connection.expireIfDue()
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
        if (!connectionModel.isInitialized()) return
        val waiting = connection.state.value as? PrimaryConnectionState.Waiting
        outState.putInt(PAIRING_REQUEST_CODE, connection.lastRequestCode)
        if (waiting != null) {
            outState.putString(PAIRING_TOKEN, waiting.receipt.token)
            outState.putLong(PAIRING_DEADLINE, waiting.deadlineMs)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (checkManagementAccess()) {
            connection.receiveResult(requestCode, resultCode == Activity.RESULT_OK)
        }
    }

    override fun onProductAccessLost() {
        foreground = false
        stopRefresh()
        revocation?.cancel()
        if (connectionModel.isInitialized()) connection.close()
    }

    private fun stopRefresh() {
        refresh?.cancel()
        refresh = null
        status = PrimarySharingView.Unavailable
    }

    private fun startRefresh() {
        stopRefresh()
        if (!foreground || mutating || !checkManagementAccess()) return
        refresh = lifecycleScope.launch {
            while (foreground && checkManagementAccess()) {
                val receipt = connection.receipt
                val next = withContext(Dispatchers.IO) { primarySharing.view() }
                if (!checkManagementAccess()) break
                status = next
                if (next == PrimarySharingView.Inactive && receipt != null) {
                    connection.receiveResult(receipt.requestCode, accepted = false)
                }
                delay(REFRESH_MS)
            }
        }
    }

    @Composable
    private fun SharingControls() {
        val connectionState by connection.state.collectAsState()
        SettingsSection(stringResource(R.string.status_sharing_outgoing)) {
            SectionRow { Hint(stringResource(R.string.status_sharing_explanation)) }
            SectionRow { Hint(stringResource(status.connectionStatusLabel)) }
            when (status) {
                PrimarySharingView.Inactive -> LinkItem(
                    title = stringResource(R.string.status_sharing_pair_action),
                    enabled = !mutating && connectionState == PrimaryConnectionState.Idle,
                    onClick = ::beginConnection,
                )
                PrimarySharingView.Pending, PrimarySharingView.Shared, PrimarySharingView.Unavailable -> {
                    ConnectionDisconnectAction(
                        enabled = !mutating && connectionState.canDisconnect,
                        onClick = ::disconnect,
                    )
                }
            }
        }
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

    private fun disconnect() {
        if (mutating || !checkManagementAccess() || !connection.state.value.canDisconnect) return
        val receipt = connection.receipt
        mutating = true
        stopRefresh()
        revocation = lifecycleScope.launch {
            val revoked = withContext(Dispatchers.IO) { primarySharing.revoke() }
            mutating = false
            if (!checkManagementAccess()) return@launch
            if (revoked && receipt != null) connection.receiveResult(receipt.requestCode, accepted = false)
            if (!revoked) {
                Toast.makeText(
                    this@PrimaryConnectionActivity,
                    R.string.status_sharing_revoke_failed,
                    Toast.LENGTH_LONG,
                ).show()
            }
            startRefresh()
        }
    }

    companion object {
        private const val PAIRING_REQUEST_CODE = "statusSharingRequestCode"
        private const val PAIRING_TOKEN = "statusSharingPairingToken"
        private const val PAIRING_DEADLINE = "statusSharingPairingDeadline"
        private const val REFRESH_MS = 1_000L

        internal fun intent(context: Context): Intent = Intent(context, PrimaryConnectionActivity::class.java)

        internal fun connectCompanionIntent(context: Context): Intent =
            intent(context).putExtra(EXTRA_CONNECT_COMPANION, true)
    }
}
