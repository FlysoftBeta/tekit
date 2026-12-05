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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import app.tekit.ui.SectionCard
import app.tekit.vpn.VpnController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The four prerequisites as the App knows them. A null item is one the App could not read itself
 * (Android 12+ hides `always_on_vpn_app` from apps); it does not hold the gate shut, and
 * teksystemd's snapshot settles it once attached.
 */
internal data class PermissionView(
    val accessibility: Boolean?,
    val activateVpn: Boolean?,
    val alwaysOnVpn: Boolean?,
    val lockdown: Boolean?,
) {
    private val items get() = listOf(accessibility, activateVpn, alwaysOnVpn, lockdown)

    /** Some item is known to be missing. */
    val missing: Boolean get() = items.any { it == false }

    val satisfied: Boolean get() = items.all { it == true }

    companion object {
        fun of(snapshot: PermissionSnapshot) = PermissionView(
            accessibility = snapshot.accessibility,
            activateVpn = snapshot.activateVpn,
            alwaysOnVpn = snapshot.alwaysOnVpn,
            lockdown = snapshot.lockdown,
        )
    }
}

/** Local reads of the four prerequisites, used while teksystemd is not attached yet. */
internal object PermissionChecks {
    private const val TAG = "PermissionChecks"

    fun read(context: Context): PermissionView {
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
        return PermissionView(
            accessibility = EngineerModeActivation.isAccessibilityEnabled(context),
            activateVpn = activateVpn,
            alwaysOnVpn = readSecure(context, app.tekit.protocol.Endpoints.SETTING_ALWAYS_ON_VPN_APP)
                ?.let { it.value == context.packageName },
            lockdown = readSecure(context, app.tekit.protocol.Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN)
                ?.let { it.value == "1" },
        )
    }

    fun accessibilitySettings(context: Context): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun vpnSettings(): Intent = Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** The system VPN consent dialog; null when the App already holds the consent. */
    fun vpnConsent(context: Context): Intent? = VpnController.consentIntent(context)

    /** A readable setting, unset as a null [Readable.value]; null when the App may not read it. */
    private fun readSecure(context: Context, key: String): Readable? = try {
        Readable(Settings.Secure.getString(context.contentResolver, key))
    } catch (failure: SecurityException) {
        Log.i(TAG, "The App may not read the secure setting $key: ${failure.message}")
        null
    }

    private class Readable(val value: String?)
}

internal data class PermissionGateUiState(
    val snapshot: PermissionView? = null,
    val daemonConnected: Boolean = false,
    val checking: Boolean = true,
    val error: RpcError? = null,
)

/**
 * The permission state shown by the startup gate and the status page.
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
        val connected = SystemdConnection.state.value.connected
        if (!connected) {
            mutableState.value = PermissionGateUiState(
                snapshot = PermissionChecks.read(context),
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
                daemonConnected = true,
                checking = false,
                error = failure.toError(),
            )
            return
        }
        mutableState.value = PermissionGateUiState(
            snapshot = PermissionView.of(permissions),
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
    val state by viewModel.state.collectAsStateWithLifecycle()
    val open = rememberSettingsLauncher(viewModel)
    LaunchedEffect(Unit) { viewModel.refresh() }
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.gate_title)) }) }) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = stringResource(R.string.gate_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            item { PermissionCard(snapshot = state.snapshot, open = open) }
            item {
                Button(onClick = viewModel::refresh, enabled = !state.checking) {
                    Text(stringResource(R.string.gate_recheck))
                }
            }
        }
    }
}

/**
 * Opens a system settings screen and re-reads the permissions when it returns; a null intent only
 * re-reads.
 */
@Composable
internal fun rememberSettingsLauncher(viewModel: PermissionGateViewModel): (Intent?) -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        viewModel.refresh()
    }
    return { intent ->
        viewModel.refresh()
        if (intent != null) launcher.launch(intent)
    }
}

/** The four prerequisites, each with its system settings entry while it is missing. */
@Composable
internal fun PermissionCard(snapshot: PermissionView?, open: (Intent?) -> Unit) {
    val context = LocalContext.current
    SectionCard(stringResource(R.string.status_permissions_title)) {
        PermissionRow(
            title = stringResource(R.string.gate_accessibility),
            detail = stringResource(R.string.gate_accessibility_hint),
            ok = snapshot?.accessibility,
            onSettings = { open(PermissionChecks.accessibilitySettings(context)) },
        )
        PermissionRow(
            title = stringResource(R.string.gate_activate_vpn),
            detail = stringResource(R.string.gate_activate_vpn_hint),
            ok = snapshot?.activateVpn,
            onSettings = { open(PermissionChecks.vpnConsent(context) ?: PermissionChecks.vpnSettings()) },
        )
        PermissionRow(
            title = stringResource(R.string.gate_always_on),
            detail = stringResource(R.string.gate_always_on_hint),
            ok = snapshot?.alwaysOnVpn,
            onSettings = { open(PermissionChecks.vpnSettings()) },
        )
        PermissionRow(
            title = stringResource(R.string.gate_lockdown),
            detail = stringResource(R.string.gate_lockdown_hint),
            ok = snapshot?.lockdown,
            onSettings = { open(PermissionChecks.vpnSettings()) },
        )
    }
}

@Composable
private fun PermissionRow(title: String, detail: String, ok: Boolean?, onSettings: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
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
            if (ok == null) {
                Text(
                    text = stringResource(R.string.gate_unknown),
                    color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (ok == true) {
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
