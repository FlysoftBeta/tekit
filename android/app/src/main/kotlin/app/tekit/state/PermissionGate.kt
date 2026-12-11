package app.tekit.state

import android.app.AppOpsManager
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.tekit.EngineerModeActivation
import app.tekit.R
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.ui.SettingsItem
import app.tekit.ui.SettingsPage
import app.tekit.ui.SettingsSection
import app.tekit.ui.SettingsSectionScope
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
                delay(POLL_INTERVAL_MS)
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
                error = failure.toError(),
            )
            return
        }
        mutableState.value = PermissionGateUiState(
            snapshot = PermissionView.of(permissions),
            daemonConnected = true,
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
        /** The screens have no refresh button; this poll is what keeps them current. */
        const val POLL_INTERVAL_MS = 5_000L
        const val REPAIR_MIN_INTERVAL_MS = 10_000L
    }
}

/** The forced startup gate: no back navigation until the four permissions are satisfied. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PermissionGateScreen(viewModel: PermissionGateViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val open = rememberSettingsLauncher(viewModel)
    val context = LocalContext.current
    LaunchedEffect(Unit) { viewModel.refresh() }
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.gate_title)) }) }) { padding ->
        Box(Modifier.padding(padding)) {
            SettingsPage {
                Text(
                    text = stringResource(R.string.gate_hint),
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                SettingsSection(title = null) {
                    permissionRows(context, state.snapshot, open)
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

/** The four prerequisites; a missing one opens its system settings screen. */
internal fun SettingsSectionScope.permissionRows(context: Context, snapshot: PermissionView?, open: (Intent?) -> Unit) {
    permissionRow(
        title = context.getString(R.string.gate_accessibility),
        detail = context.getString(R.string.gate_accessibility_hint),
        ok = snapshot?.accessibility,
        onSettings = { open(PermissionChecks.accessibilitySettings(context)) },
    )
    permissionRow(
        title = context.getString(R.string.gate_activate_vpn),
        detail = context.getString(R.string.gate_activate_vpn_hint),
        ok = snapshot?.activateVpn,
        onSettings = { openVpnSettings(context, open) },
    )
    permissionRow(
        title = context.getString(R.string.gate_always_on),
        detail = context.getString(R.string.gate_always_on_hint),
        ok = snapshot?.alwaysOnVpn,
        onSettings = { open(PermissionChecks.vpnSettings()) },
    )
    permissionRow(
        title = context.getString(R.string.gate_lockdown),
        detail = context.getString(R.string.gate_lockdown_hint),
        ok = snapshot?.lockdown,
        onSettings = { open(PermissionChecks.vpnSettings()) },
    )
}

/**
 * Opens the system VPN consent dialog; when it is disabled (the App's default policy) the system
 * VPN settings screen stands in for it.
 */
private fun openVpnSettings(context: Context, open: (Intent?) -> Unit) {
    val consent = PermissionChecks.vpnConsent(context)
    if (consent == null) {
        open(PermissionChecks.vpnSettings())
        return
    }
    try {
        open(consent)
    } catch (failure: ActivityNotFoundException) {
        open(PermissionChecks.vpnSettings())
    }
}

private fun SettingsSectionScope.permissionRow(title: String, detail: String, ok: Boolean?, onSettings: () -> Unit) =
    row { shapes ->
        // A clickable segmented row keeps the height it had when its status line was shown.
        key(ok) {
            SettingsItem(
                shapes = shapes,
                title = title,
                onClick = if (ok == true) null else onSettings,
                supporting = {
                    Column {
                        Text(detail)
                        if (ok == null) {
                            Text(stringResource(R.string.gate_unknown), color = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                },
                trailing = {
                    if (ok == true) {
                        Text(stringResource(R.string.gate_ok), color = MaterialTheme.colorScheme.primary)
                    } else {
                        FilledTonalButton(onClick = onSettings) { Text(stringResource(R.string.gate_open_settings)) }
                    }
                },
            )
        }
    }
