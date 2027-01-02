package app.tekit.ui

import android.os.Build
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.bridge.SprdStartupSettings
import app.tekit.protocol.SprdStartupStatus
import app.tekit.protocol.FloatingAvailability
import app.tekit.state.AppConfig
import app.tekit.vpn.VpnState

/** Everything tekit needs to run: daemon activation, the VPN state, the permissions and the session. */
@Composable
internal fun StatusScreen(
    snapshot: ProductRuntime.Snapshot,
    busy: Boolean,
    vpnState: VpnState,
    activation: ActivationUi,
    onActivate: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onStartVpn: () -> Unit,
    onRepair: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onStopApp: () -> Unit,
    onStopDaemon: () -> Unit,
    sprdStartup: SprdStartupStatus?,
    onOpenBatterySettings: () -> Unit,
) {
    val connected = snapshot.daemonConnected
    val canStopApp = !busy && !activation.running
    var stopTarget by remember { mutableStateOf<StopTarget?>(null) }
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.vpn_title)) {
                SettingsItem(
                    title = stringResource(R.string.vpn_connection),
                    icon = TekitIcons.Vpn,
                    trailing = { VpnStateValue(vpnState) },
                )
                if (vpnState is VpnState.Stopped || vpnState is VpnState.Failed) {
                    SettingsItem(
                        title = stringResource(
                            if (vpnState is VpnState.Failed) R.string.vpn_retry
                            else R.string.vpn_start,
                        ),
                        summary = if (vpnState is VpnState.Failed) {
                            vpnStateLabel(LocalContext.current, vpnState)
                        } else null,
                        icon = TekitIcons.Play,
                        enabled = connected && !busy && !snapshot.state.notHydrated,
                        onClick = onStartVpn,
                    )
                }
            }
            PermissionsSection(snapshot, onRepair)
            val floatingStatus = when {
                Build.VERSION.SDK_INT != Build.VERSION_CODES.P -> R.string.floating_unsupported
                !connected || snapshot.state.notHydrated -> R.string.floating_unavailable
                snapshot.floating == FloatingAvailability.RESTART_REQUIRED -> R.string.floating_restart_required
                snapshot.floating == FloatingAvailability.DISABLED -> R.string.floating_disabled
                snapshot.floating == FloatingAvailability.READY && !activation.serviceConnected -> R.string.floating_overlay_off
                snapshot.floating == FloatingAvailability.READY -> R.string.floating_ready
                else -> R.string.floating_unavailable
            }
            SettingsSection(stringResource(R.string.floating_title)) {
                SettingsItem(
                    title = stringResource(R.string.floating_status),
                    summary = stringResource(floatingStatus),
                    icon = TekitIcons.Floating,
                )
            }
            if (SprdStartupSettings.supported) {
                SprdStartupSection(sprdStartup, onOpenBatterySettings)
            }
        },
    ) {
        HeroCard(
            icon = TekitIcons.Daemon,
            title = stringResource(
                if (connected) R.string.status_daemon_ok else R.string.status_daemon_off,
            ),
            summary = if (connected) {
                snapshot.statusText
            } else {
                activation.message ?: snapshot.statusText
            },
            tone = if (connected) HeroTone.Good else HeroTone.Problem,
            actions = if (connected) {
                null
            } else {
                {
                    if (activation.running) {
                        LinearProgressIndicator()
                    } else {
                        Button(onClick = onActivate) {
                            ButtonIcon(TekitIcons.Bolt)
                            Text(stringResource(R.string.activation_start))
                        }
                    }
                }
            },
        )
        SettingsSection(stringResource(R.string.activation_title)) {
            SwitchItem(
                title = stringResource(R.string.activation_auto),
                summary = stringResource(R.string.activation_auto_summary),
                icon = TekitIcons.Bolt,
                checked = snapshot.state.config.autoActivation,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(autoActivation = checked) } },
            )
            LinkItem(
                title = stringResource(R.string.activation_service),
                icon = TekitIcons.Accessibility,
                onClick = onOpenAccessibility,
                value = {
                    StatusValue(
                        ok = activation.serviceConnected,
                        okText = stringResource(R.string.state_connected),
                        problemText = stringResource(R.string.state_disconnected),
                    )
                },
            )
        }
        SessionSection(snapshot)
        SettingsSection(stringResource(R.string.status_stop_section)) {
            LinkItem(
                title = stringResource(R.string.app_stop),
                summary = stringResource(R.string.app_stop_summary),
                icon = TekitIcons.Power,
                destructive = true,
                enabled = canStopApp,
                onClick = { stopTarget = StopTarget.App },
            )
            if (connected) {
                LinkItem(
                    title = stringResource(R.string.daemon_stop),
                    icon = TekitIcons.Power,
                    destructive = true,
                    enabled = !busy,
                    onClick = { stopTarget = StopTarget.Daemon },
                )
            }
        }
    }
    stopTarget?.let { target ->
        val stoppingApp = target == StopTarget.App
        ConfirmDialog(
            title = stringResource(if (stoppingApp) R.string.app_stop else R.string.daemon_stop),
            text = stringResource(if (stoppingApp) R.string.app_stop_confirm else R.string.daemon_stop_confirm),
            confirmLabel = stringResource(R.string.status_stop_action),
            destructive = true,
            onConfirm = {
                stopTarget = null
                when (target) {
                    StopTarget.App -> if (canStopApp) onStopApp()
                    StopTarget.Daemon -> onStopDaemon()
                }
            },
            onDismiss = { stopTarget = null },
        )
    }
}

private enum class StopTarget { App, Daemon }

@Composable
private fun SprdStartupSection(status: SprdStartupStatus?, onOpenBatterySettings: () -> Unit) {
    val context = LocalContext.current
    var showGuide by remember { mutableStateOf(false) }
    SettingsSection(stringResource(R.string.sprd_startup_title)) {
        SprdStartupRow(R.string.sprd_startup_auto_launch, status?.autoLaunch)
        SprdStartupRow(R.string.sprd_startup_secondary_launch, status?.secondaryLaunch)
        SprdStartupRow(R.string.sprd_startup_cleanup_exempt, status?.lockscreenCleanupExempt)
        LinkItem(
            title = stringResource(R.string.sprd_startup_guide),
            icon = TekitIcons.OpenExternal,
            onClick = { showGuide = true },
        )
    }
    if (showGuide) {
        ConfirmDialog(
            title = stringResource(R.string.sprd_startup_guide),
            text = stringResource(
                R.string.sprd_startup_instructions,
                remember(context) { context.applicationInfo.loadLabel(context.packageManager).toString() },
            ),
            confirmLabel = stringResource(R.string.sprd_battery_settings_open),
            onConfirm = {
                showGuide = false
                onOpenBatterySettings()
            },
            onDismiss = { showGuide = false },
        )
    }
}

@Composable
private fun SprdStartupRow(title: Int, allowlisted: Boolean?) {
    if (allowlisted == null) return
    SettingsItem(
        title = stringResource(title),
        icon = TekitIcons.Power,
        trailing = {
            StatusValue(
                ok = allowlisted,
                okText = stringResource(R.string.sprd_startup_allowlisted),
                problemText = stringResource(R.string.sprd_startup_not_allowlisted),
            )
        },
    )
}

@Composable
private fun SessionSection(snapshot: ProductRuntime.Snapshot) {
    val context = LocalContext.current
    val status = snapshot.daemonStatus
    SettingsSection(stringResource(R.string.session_title)) {
        DetailRow(
            label = stringResource(R.string.session_app_version),
            value = remember(context) { appVersion(context) },
        )
        if (status == null) {
            SectionRow { Hint(stringResource(R.string.session_empty)) }
        } else {
            DetailRow(
                label = stringResource(R.string.session_protocol),
                value = status.protocolVersion.toString(),
            )
            DetailRow(label = stringResource(R.string.session_state), value = status.state.name)
            DetailRow(label = stringResource(R.string.session_pid), value = status.pid.toString())
            DetailRow(label = stringResource(R.string.session_uid), value = status.uid.toString())
        }
    }
}

/** The four system gates the daemon grants, and the repair action for them. */
@Composable
private fun PermissionsSection(snapshot: ProductRuntime.Snapshot, onRepair: () -> Unit) {
    val permissions = snapshot.permissions
    SettingsSection(stringResource(R.string.permissions_title)) {
        SettingsItem(
            title = stringResource(R.string.permission_accessibility),
            icon = TekitIcons.Accessibility,
            trailing = { StatusValue(permissions?.accessibility) },
        )
        SettingsItem(
            title = stringResource(R.string.permission_vpn_appop),
            summary = stringResource(R.string.permission_vpn_appop_summary),
            icon = TekitIcons.Vpn,
            trailing = { StatusValue(permissions?.vpnAppOp) },
        )
        SettingsItem(
            title = stringResource(R.string.permission_always_on),
            summary = stringResource(R.string.permission_always_on_summary),
            icon = TekitIcons.Network,
            trailing = { StatusValue(permissions?.alwaysOnVpn) },
        )
        SettingsItem(
            title = stringResource(R.string.permission_lockdown),
            summary = stringResource(R.string.permission_lockdown_summary),
            icon = TekitIcons.Lock,
            trailing = { StatusValue(permissions?.lockdown) },
        )
        SettingsItem(
            title = stringResource(R.string.permissions_repair),
            icon = TekitIcons.Repair,
            enabled = snapshot.daemonConnected,
            onClick = onRepair,
        )
    }
}

@Composable
private fun VpnStateValue(state: VpnState) {
    val context = LocalContext.current
    StatusValue(
        ok = when (state) {
            is VpnState.Running -> true
            VpnState.Starting -> null
            VpnState.Stopped, is VpnState.Failed -> false
        },
        okText = vpnStateLabel(context, state),
        problemText = stringResource(
            if (state is VpnState.Failed) R.string.vpn_state_failed_short else R.string.vpn_state_stopped,
        ),
        unknownText = vpnStateLabel(context, state),
    )
}
