package app.tekit.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.AssistantActivity
import app.tekit.BuildConfig
import app.tekit.R
import app.tekit.install.SelfUpdate
import app.tekit.install.SelfUpdateState
import app.tekit.install.UpdatePackage
import app.tekit.install.labelRes
import app.tekit.install.running
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.describe
import app.tekit.state.ActionState
import app.tekit.state.ConfigViewModel
import app.tekit.state.LocalPolicyRoute
import app.tekit.state.ProductRuntime
import app.tekit.state.SystemdConnection
import app.tekit.state.connected
import app.tekit.vpn.LocalAdminController
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.launch

/** Device-level settings in system-settings style rows; rows that need the daemon hide without it. */
@Composable
internal fun SystemScreen(
    config: ConfigViewModel,
    onManagedApps: () -> Unit,
    onAlwaysRunApps: () -> Unit,
    onLogCollect: () -> Unit,
) {
    val state by config.state.collectAsStateWithLifecycle()
    val updateState by SelfUpdate.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val appState by ProductRuntime.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val daemonConnected = connection.connected
    var showUpdatePicker by remember { mutableStateOf(false) }
    var showUninstall by remember { mutableStateOf(false) }
    var showStopDaemon by remember { mutableStateOf(false) }
    var localPolicyExpanded by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var localAdmin by remember { mutableStateOf<ActionState>(ActionState.Idle) }
    if (showUpdatePicker) {
        FilePickerDialog(
            title = stringResource(R.string.system_update_pick),
            accept = UpdatePackage::isPackageFile,
            onDismiss = { showUpdatePicker = false },
            onPick = { file ->
                showUpdatePicker = false
                SelfUpdate.install(file)
            },
        )
    }
    (updateState as? SelfUpdateState.Unpacking)?.volumeRequest?.let { request ->
        // Keyed by volume so each request opens a fresh picker in the previous volume's folder.
        key(request.number) {
            FilePickerDialog(
                title = stringResource(R.string.update_volume_pick, request.number),
                accept = UpdatePackage::isPackageFile,
                onDismiss = { SelfUpdate.provideVolume(null) },
                onPick = SelfUpdate::provideVolume,
                initialDirectory = request.directory,
            )
        }
    }
    if (showUninstall) UninstallDialog(onDismiss = { showUninstall = false })
    if (showStopDaemon) StopDaemonDialog(onDismiss = { showStopDaemon = false })
    val updateSummary = updateSummary(updateState)
    val versionValue = stringResource(R.string.system_version_value, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    val errorColor = MaterialTheme.colorScheme.error
    SettingsPage {
        ActionFeedback(state.action, Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
        ActionFeedback(localAdmin, Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
        SettingsSection(stringResource(R.string.system_network)) {
            switchItem(
                title = context.getString(R.string.system_find_process),
                summary = context.getString(R.string.system_find_process_summary),
                checked = state.findProcess,
                onCheckedChange = config::setFindProcess,
            )
            switchItem(
                title = context.getString(R.string.system_block_vpn_consent),
                summary = context.getString(R.string.system_block_vpn_consent_summary),
                checked = state.blockVpnConsent,
                onCheckedChange = config::setBlockVpnConsent,
            )
        }
        SettingsSection(stringResource(R.string.system_apps)) {
            item(
                title = context.getString(R.string.managed_apps),
                summary = context.getString(R.string.managed_apps_summary),
                onClick = onManagedApps,
            )
            item(
                title = context.getString(R.string.always_run_apps),
                summary = context.getString(R.string.always_run_apps_summary),
                onClick = onAlwaysRunApps,
            )
        }
        SettingsSection(stringResource(R.string.system_advanced)) {
            switchItem(
                title = context.getString(R.string.system_usb),
                checked = state.usbDebugging,
                onCheckedChange = config::setUsbDebugging,
            )
            val baseline = appState?.displayBaseDensity
            if (daemonConnected && baseline != null) row { shapes -> DisplayRow(baseline, shapes) }
            item(
                title = context.getString(R.string.log_collect),
                summary = context.getString(R.string.log_collect_summary),
                onClick = onLogCollect,
            )
            switchItem(
                title = context.getString(R.string.system_block_telemetry),
                summary = context.getString(R.string.system_block_telemetry_summary),
                checked = state.blockTelemetry,
                onCheckedChange = config::setBlockTelemetry,
            )
            switchItem(
                title = context.getString(R.string.system_local_policy),
                summary = context.getString(R.string.system_local_policy_summary),
                checked = state.useLocalPolicy,
                onCheckedChange = config::setUseLocalPolicy,
                expanded = localPolicyExpanded.takeIf { state.useLocalPolicy },
                onExpandedChange = { localPolicyExpanded = it },
            )
            if (state.useLocalPolicy && localPolicyExpanded) {
                for (route in LocalPolicyRoute.entries) {
                    switchItem(
                        title = context.getString(route.label),
                        checked = route.read(state.localPolicy),
                        onCheckedChange = { config.setLocalPolicyRoute(route, it) },
                        subordinate = true,
                    )
                }
            }
            item(
                title = context.getString(R.string.system_local_admin),
                summary = context.getString(R.string.system_local_admin_summary),
                onClick = {
                    // Without the VPN the MITM is not intercepting, so local-admin mode would do nothing.
                    if (VpnController.state.value !is VpnState.Running) {
                        localAdmin = ActionState.Failed(
                            RpcError(ErrorCode.UNAVAILABLE, context.getString(R.string.system_local_admin_vpn_off)),
                        )
                    } else {
                        localAdmin = ActionState.Idle
                        scope.launch {
                            // The routes mock before the login activity runs its first request.
                            LocalAdminController.activate()
                            launchLocalAdmin(context, daemonConnected)?.let { localAdmin = ActionState.Failed(it) }
                        }
                    }
                },
            )
            switchItem(
                title = context.getString(R.string.system_documents_ui),
                summary = context.getString(R.string.system_documents_ui_summary),
                checked = state.allowDocumentsUi,
                onCheckedChange = config::setAllowDocumentsUi,
            )
            switchItem(
                title = context.getString(R.string.system_bluetooth),
                summary = context.getString(R.string.system_bluetooth_summary),
                checked = state.allowBluetooth,
                onCheckedChange = config::setAllowBluetooth,
            )
            item(
                title = context.getString(R.string.system_dock),
                onClick = { context.startActivity(Intent(context, AssistantActivity::class.java)) },
            )
        }
        SettingsSection(stringResource(R.string.system_activation)) {
            switchItem(
                title = context.getString(R.string.system_auto_activation),
                checked = state.autoActivation,
                onCheckedChange = config::setAutoActivation,
            )
            if (daemonConnected) {
                item(
                    title = context.getString(R.string.system_stop_daemon),
                    onClick = { showStopDaemon = true },
                )
            }
        }
        SettingsSection(stringResource(R.string.system_update_and_uninstall)) {
            item(title = context.getString(R.string.system_version), summary = versionValue)
            if (daemonConnected) {
                item(
                    title = context.getString(R.string.system_update_pick),
                    summary = updateSummary,
                    onClick = if (updateState.running) null else ({ showUpdatePicker = true }),
                )
            }
            item(
                title = context.getString(R.string.system_uninstall),
                titleColor = errorColor,
                onClick = { showUninstall = true },
            )
        }
    }
}

/** Opens the OEM admin login through the daemon when it is connected, else from the App; null on success. */
private suspend fun launchLocalAdmin(context: Context, daemonConnected: Boolean): RpcError? {
    var daemonFailure: String? = null
    if (daemonConnected) {
        try {
            SystemdConnection.call(Methods.SystemdStartActivity, StartActivityParams(Endpoints.MDM_ADMIN_LOGIN_ACTIVITY))
            return null
        } catch (failure: RpcException) {
            daemonFailure = failure.describe()
        }
    }
    val component = checkNotNull(ComponentName.unflattenFromString(Endpoints.MDM_ADMIN_LOGIN_ACTIVITY))
    return try {
        context.startActivity(Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (failure: RuntimeException) {
        val reason = listOfNotNull(daemonFailure, failure.describe()).joinToString("; ")
        RpcError(ErrorCode.UNAVAILABLE, context.getString(R.string.system_local_admin_failed, reason))
    }
}

@Composable
private fun updateSummary(state: SelfUpdateState): String? {
    val status = when (state) {
        SelfUpdateState.Idle, is SelfUpdateState.Unpacking -> null
        is SelfUpdateState.Uploading -> state.status
        is SelfUpdateState.Applying -> state.status
        is SelfUpdateState.Done -> state.status
        is SelfUpdateState.Failed -> return state.error.message
    } ?: return null
    val phase = stringResource(status.phase.labelRes())
    val detail = status.detail?.takeIf { it.isNotBlank() }
    return if (detail == null) phase else "$phase · $detail"
}

/** Confirms and sends `systemd.stop`; the dialog stays open with the error when the daemon refuses. */
@Composable
private fun StopDaemonDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var action by remember { mutableStateOf<ActionState>(ActionState.Idle) }
    val running = action == ActionState.Running
    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(stringResource(R.string.system_stop_daemon)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.system_stop_daemon_confirm))
                ActionFeedback(action)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !running,
                onClick = {
                    action = ActionState.Running
                    scope.launch {
                        try {
                            SystemdConnection.call(Methods.SystemdStop, Unit)
                            onDismiss()
                        } catch (failure: RpcException) {
                            action = ActionState.Failed(failure.toError())
                        }
                    }
                },
            ) { Text(stringResource(R.string.system_stop_daemon_action)) }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
