package app.tekit

import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.ui.labelRes
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Local reads of the four prerequisites, used while teksystemd is not attached yet. */
internal object PermissionChecks {
    private const val TAG = "PermissionChecks"

    fun read(context: Context): PermissionSnapshot {
        val activateVpn = try {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            @Suppress("DEPRECATION")
            appOps?.checkOpNoThrow(
                app.tekit.protocol.Endpoints.APP_OP_ACTIVATE_VPN,
                Process.myUid(),
                context.packageName,
            ) == AppOpsManager.MODE_ALLOWED
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not read the ACTIVATE_VPN app-op", failure)
            false
        }
        return PermissionSnapshot(
            accessibility = EngineerModeActivation.isAccessibilityEnabled(context),
            activateVpn = activateVpn,
            alwaysOnVpn = readSecure(context, app.tekit.protocol.Endpoints.SETTING_ALWAYS_ON_VPN_APP) ==
                context.packageName,
            lockdown = readSecure(context, app.tekit.protocol.Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN) == "1",
        )
    }

    fun accessibilitySettings(context: Context): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun vpnSettings(): Intent = Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** The system VPN consent dialog; null when the App already holds the consent. */
    fun vpnConsent(context: Context): Intent? = VpnController.consentIntent(context)

    private fun readSecure(context: Context, key: String): String? = try {
        Settings.Secure.getString(context.contentResolver, key)
    } catch (failure: SecurityException) {
        null
    }
}

internal data class PermissionGateUiState(
    val snapshot: PermissionSnapshot? = null,
    val fromDaemon: Boolean = false,
    val daemonConnected: Boolean = false,
    val checking: Boolean = true,
    val error: RpcError? = null,
)

/**
 * The permission state shown by the startup gate, the home status card and the repair page.
 * teksystemd's guard repairs what it can; the App asks it for the authoritative snapshot and
 * falls back to local reads when the daemon is not attached.
 */
internal class PermissionGateViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(PermissionGateUiState())
    val state: StateFlow<PermissionGateUiState> = mutableState.asStateFlow()

    private var monitoring: Job? = null
    private var lastRepairAt = 0L

    fun startMonitoring() {
        if (monitoring != null) return
        monitoring = viewModelScope.launch {
            while (true) {
                refreshNow()
                delay(REPAIR_INTERVAL_MS)
            }
        }
    }

    fun stopMonitoring() {
        monitoring?.cancel()
        monitoring = null
    }

    fun refresh() {
        viewModelScope.launch { refreshNow() }
    }

    private suspend fun refreshNow() {
        val context = getApplication<Application>()
        runCatching { StartupCoordinator.start(context) }
            .onFailure { Log.w(TAG, "Could not start the activation", it) }
        val connected = SystemdConnection.state.value.connection is Connection.Connected
        if (!connected) {
            mutableState.value = PermissionGateUiState(
                snapshot = PermissionChecks.read(context),
                fromDaemon = false,
                daemonConnected = false,
                checking = false,
            )
            return
        }
        val permissions = try {
            repairIfDue()
            SystemdConnection.call(Methods.SystemdPermissions, Unit)
        } catch (failure: RpcException) {
            mutableState.value = PermissionGateUiState(
                snapshot = PermissionChecks.read(context),
                fromDaemon = false,
                daemonConnected = true,
                checking = false,
                error = failure.toError(),
            )
            return
        }
        mutableState.value = PermissionGateUiState(
            snapshot = permissions,
            fromDaemon = true,
            daemonConnected = true,
            checking = false,
        )
    }

    private suspend fun repairIfDue() {
        val now = System.currentTimeMillis()
        if (now - lastRepairAt < REPAIR_MIN_INTERVAL_MS) return
        lastRepairAt = now
        try {
            SystemdConnection.call(Methods.SystemdRepairPermissions, Unit)
        } catch (failure: RpcException) {
            Log.w(TAG, "The daemon could not repair the permissions", failure)
        }
    }

    private companion object {
        const val TAG = "PermissionGate"
        const val REPAIR_INTERVAL_MS = 60_000L
        const val REPAIR_MIN_INTERVAL_MS = 10_000L
    }
}

/** The forced startup gate: no back navigation until the four permissions are satisfied. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PermissionGateScreen(viewModel: PermissionGateViewModel) {
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.gate_title)) }) }) { padding ->
        PermissionContent(
            viewModel = viewModel,
            modifier = Modifier.padding(padding),
        )
    }
}

/** Permission checks plus the daemon/VPN entries; used by the gate and the repair page. */
@Composable
internal fun PermissionContent(
    viewModel: PermissionGateViewModel,
    modifier: Modifier = Modifier,
    onEnvironment: (() -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        viewModel.refresh()
    }
    LaunchedEffect(Unit) { viewModel.refresh() }
    val open = { intent: Intent? ->
        viewModel.refresh()
        if (intent != null) launcher.launch(intent)
    }
    val snapshot = state.snapshot
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                text = stringResource(if (onEnvironment == null) R.string.gate_hint else R.string.repair_hint),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        item {
            GateItem(
                title = stringResource(R.string.gate_accessibility),
                detail = stringResource(R.string.gate_accessibility_hint),
                ok = snapshot?.accessibility == true,
                onSettings = { open(PermissionChecks.accessibilitySettings(context)) },
            )
        }
        item {
            GateItem(
                title = stringResource(R.string.gate_activate_vpn),
                detail = stringResource(R.string.gate_activate_vpn_hint),
                ok = snapshot?.activateVpn == true,
                onSettings = {
                    open(PermissionChecks.vpnConsent(context) ?: PermissionChecks.vpnSettings())
                },
            )
        }
        item {
            GateItem(
                title = stringResource(R.string.gate_always_on),
                detail = stringResource(R.string.gate_always_on_hint),
                ok = snapshot?.alwaysOnVpn == true,
                onSettings = { open(PermissionChecks.vpnSettings()) },
            )
        }
        item {
            GateItem(
                title = stringResource(R.string.gate_lockdown),
                detail = stringResource(R.string.gate_lockdown_hint),
                ok = snapshot?.lockdown == true,
                onSettings = { open(PermissionChecks.vpnSettings()) },
            )
        }
        item {
            val daemon = if (state.daemonConnected) {
                stringResource(R.string.gate_daemon_connected)
            } else {
                stringResource(R.string.gate_daemon_disconnected)
            }
            Text(
                text = stringResource(R.string.gate_daemon, daemon),
                color = if (state.daemonConnected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            state.error?.let { error ->
                Text(
                    text = stringResource(R.string.gate_daemon_error, error.message),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = stringResource(R.string.repair_vpn, stringResource(vpnState.labelRes())),
                style = MaterialTheme.typography.bodyMedium,
            )
            (vpnState as? VpnState.Failed)?.let { failure ->
                Text(
                    text = failure.message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = viewModel::refresh, enabled = !state.checking) {
                    Text(stringResource(R.string.gate_recheck))
                }
                if (vpnState is VpnState.Failed || vpnState is VpnState.Stopped) {
                    TextButton(
                        onClick = {
                            val consent = PermissionChecks.vpnConsent(context)
                            if (consent != null) {
                                launcher.launch(consent)
                            } else {
                                VpnController.start(context)
                                viewModel.refresh()
                            }
                        },
                    ) {
                        Text(stringResource(R.string.repair_vpn_retry))
                    }
                }
            }
            onEnvironment?.let { openEnvironment ->
                TextButton(onClick = openEnvironment) {
                    Text(stringResource(R.string.repair_environment))
                }
            }
        }
    }
}

@Composable
private fun GateItem(title: String, detail: String, ok: Boolean, onSettings: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = detail,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (ok) {
                Text(
                    text = stringResource(R.string.gate_ok),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                Button(onClick = onSettings) {
                    Text(stringResource(R.string.gate_open_settings))
                }
            }
        }
    }
}
