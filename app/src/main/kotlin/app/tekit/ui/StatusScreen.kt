package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import app.tekit.ipc.DaemonCommand
import app.tekit.currentUserId
import app.tekit.primary.PrimarySnapshot
import app.tekit.R
import app.tekit.protocol.describe
import app.tekit.sharing.PrimaryConnectionActivity
import app.tekit.state.AppConfig
import app.tekit.vpn.VpnState

/** Daemon session, activation, VPN connection and accessibility status. */
@Composable
internal fun StatusScreen(
    snapshot: PrimarySnapshot,
    busy: Boolean,
    vpnState: VpnState,
    accessibilityConnected: Boolean?,
    onOpenEngineerMode: () -> Unit,
    onOpenNetwork: () -> Unit,
    onRepair: () -> Unit,
    onStopDaemon: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    val connected = snapshot.daemonReady
    var confirmStop by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val manualCommand = remember(context) {
        runCatching {
            val sourceDir = context.applicationInfo.sourceDir
            if (sourceDir.isNullOrBlank()) {
                throw IllegalStateException(context.getString(R.string.activation_apk_missing))
            }
            DaemonCommand.command(sourceDir, currentUserId())
        }
    }
    val commandFailure = manualCommand.exceptionOrNull()
    val commandText = if (commandFailure == null) {
        manualCommand.getOrThrow()
    } else {
        stringResource(R.string.activation_command_failed, commandFailure.describe())
    }
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.vpn_title)) {
                LinkItem(
                    title = stringResource(R.string.vpn_connection),
                    summary = stringResource(
                        if (snapshot.state.vpnWanted) {
                            R.string.vpn_summary
                        } else {
                            R.string.network_vpn_disabled_summary
                        },
                    ),
                    icon = TekitIcons.Vpn,
                    onClick = onOpenNetwork,
                    value = { VpnStateValue(vpnState, snapshot.state.vpnWanted) },
                )
            }
            if (snapshot.state.companionInstalled) {
                PermissionsSection(snapshot, accessibilityConnected, onRepair)
            }
            SettingsSection(stringResource(R.string.status_sharing_title)) {
                LinkItem(
                    title = stringResource(R.string.status_sharing_outgoing),
                    onClick = { context.startActivity(PrimaryConnectionActivity.intent(context)) },
                )
            }
            SessionSection(snapshot)
            if (connected) {
                SettingsSection(stringResource(R.string.daemon_stop_section)) {
                    LinkItem(
                        title = stringResource(R.string.daemon_stop),
                        summary = stringResource(R.string.daemon_stop_summary),
                        icon = TekitIcons.Power,
                        destructive = true,
                        enabled = !busy,
                        onClick = { confirmStop = true },
                    )
                }
            }
        },
    ) {
        HeroCard(
            icon = TekitIcons.Daemon,
            title = stringResource(
                if (connected) R.string.status_daemon_ok else R.string.status_daemon_off,
            ),
            summary = snapshot.statusText,
            tone = if (connected) HeroTone.Good else HeroTone.Problem,
        )
        SettingsSection(stringResource(R.string.activation_title)) {
            SwitchItem(
                title = stringResource(R.string.activation_auto),
                summary = stringResource(
                    if (connected) {
                        R.string.activation_auto_summary
                    } else {
                        R.string.activation_auto_offline
                    },
                ),
                icon = TekitIcons.Bolt,
                checked = snapshot.state.config.autoActivation,
                enabled = !busy && (connected || snapshot.state.config.autoActivation),
                onCheckedChange = { checked ->
                    onUpdateConfig { it.copy(autoActivation = checked) }
                },
            )
            SettingsItem(
                title = stringResource(R.string.activation_manual),
                summary = stringResource(R.string.activation_manual_summary),
                icon = TekitIcons.Terminal,
            )
            SectionRow {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
                ) {
                    SelectionContainer(Modifier.weight(1f)) {
                        Text(
                            text = commandText,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    FilledTonalButton(onClick = onOpenEngineerMode) {
                        ButtonIcon(TekitIcons.OpenExternal)
                        Text(stringResource(R.string.activation_open_engineer_mode))
                    }
                }
            }
        }
    }
    if (confirmStop) {
        ConfirmDialog(
            title = stringResource(R.string.daemon_stop),
            text = stringResource(R.string.daemon_stop_confirm),
            confirmLabel = stringResource(R.string.daemon_stop_action),
            destructive = true,
            onConfirm = {
                confirmStop = false
                onStopDaemon()
            },
            onDismiss = { confirmStop = false },
        )
    }
}

@Composable
private fun SessionSection(snapshot: PrimarySnapshot) {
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
                label = stringResource(R.string.session_daemon_version),
                value = status.daemonVersion,
            )
            DetailRow(label = stringResource(R.string.session_state), value = status.state.name)
            DetailRow(label = stringResource(R.string.session_pid), value = status.pid.toString())
            DetailRow(label = stringResource(R.string.session_uid), value = status.uid.toString())
        }
    }
}

@Composable
private fun PermissionsSection(
    snapshot: PrimarySnapshot,
    accessibilityConnected: Boolean?,
    onRepair: () -> Unit,
) {
    val configured = snapshot.permissions?.accessibility
    SettingsSection(stringResource(R.string.permissions_title)) {
        SettingsItem(
            title = stringResource(R.string.permission_accessibility),
            summary = stringResource(
                R.string.permission_accessibility_configuration,
                stringResource(
                    when (configured) {
                        true -> R.string.status_enabled
                        false -> R.string.status_disabled
                        null -> R.string.permissions_unknown
                    },
                ),
            ),
            icon = TekitIcons.Accessibility,
            trailing = {
                StatusValue(
                    ok = accessibilityConnected,
                    okText = stringResource(R.string.state_connected),
                    problemText = stringResource(R.string.state_disconnected),
                )
            },
        )
        if (configured == false && accessibilityConnected != true) {
            SettingsItem(
                title = stringResource(R.string.permission_accessibility_repair),
                summary = stringResource(R.string.permission_accessibility_repair_summary),
                icon = TekitIcons.Repair,
                enabled = snapshot.daemonReady,
                onClick = onRepair,
            )
        }
    }
}

@Composable
private fun VpnStateValue(state: VpnState, vpnEnabled: Boolean) {
    val context = LocalContext.current
    if (!vpnEnabled) {
        StatusValue(
            ok = null,
            unknownText = stringResource(
                if (state is VpnState.Starting || state is VpnState.Running) {
                    R.string.vpn_state_disabling
                } else {
                    R.string.vpn_state_disabled
                },
            ),
        )
        return
    }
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
