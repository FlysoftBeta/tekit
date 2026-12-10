package app.tekit.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ActivationSession
import app.tekit.ActivationState
import app.tekit.EngineerModeActivation
import app.tekit.R
import app.tekit.messageRes
import app.tekit.protocol.Endpoints
import app.tekit.state.PermissionChecks
import app.tekit.state.PermissionGateViewModel
import app.tekit.state.SystemdConnection
import app.tekit.state.connected
import app.tekit.state.permissionRows
import app.tekit.state.rememberSettingsLauncher
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.launch

/**
 * The running state on one card. While something is wrong, a section for each broken area follows
 * with its fix: the system permissions, activating the Daemon and the VPN. Everything updates by
 * itself; there is nothing to refresh.
 */
@Composable
internal fun StatusScreen(gate: PermissionGateViewModel) {
    val permission by gate.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val activation by EngineerModeActivation.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val open = rememberSettingsLauncher(gate)
    val connected = connection.connected
    val complete = !connected || connection.status == null || connection.status?.rootd != null
    val vpnOk = vpnState is VpnState.Running || vpnState is VpnState.Starting
    val permissionsOk = permission.snapshot?.satisfied == true && permission.error == null
    val working = permissionsOk && connected && complete && vpnOk
    SettingsPage {
        RunningCard(working)
        if (working) return@SettingsPage
        if (!permissionsOk) {
            SettingsSection(stringResource(R.string.status_permissions_title)) {
                permissionRows(context, permission.snapshot, open)
            }
        }
        if (!connected) {
            SettingsSection(stringResource(R.string.status_activation_title)) {
                item(
                    title = context.getString(R.string.status_daemon_title),
                    trailing = {
                        Text(
                            text = stringResource(R.string.status_daemon_disconnected),
                            color = MaterialTheme.colorScheme.error,
                        )
                    },
                )
                item(
                    title = context.getString(R.string.status_auto_activation),
                    supporting = { AutoActivationSummary(activation) },
                    trailing = {
                        FilledTonalButton(
                            onClick = { EngineerModeActivation.start(context) },
                            enabled = activation.accessibilityEnabled && !activation.running,
                        ) {
                            Text(stringResource(R.string.activation_start))
                        }
                    },
                )
                item(
                    title = context.getString(R.string.status_manual_title),
                    supporting = {
                        ManualStart(
                            onCopy = {
                                scope.launch {
                                    val command = Endpoints.ENGINEER_DAEMON_COMMAND
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(command, command)))
                                }
                            },
                            onOpenEngineerMode = { EngineerModeActivation.openEngineerMode(context) },
                        )
                    },
                )
            }
        }
        if (!vpnOk) {
            SettingsSection(stringResource(R.string.status_vpn_title)) {
                item(
                    title = context.getString(vpnState.labelRes()),
                    summary = (vpnState as? VpnState.Failed)?.message,
                    trailing = {
                        FilledTonalButton(
                            onClick = {
                                val consent = PermissionChecks.vpnConsent(context)
                                if (consent != null) {
                                    open(consent)
                                } else {
                                    VpnController.start(context)
                                    gate.refresh()
                                }
                            },
                        ) {
                            Text(stringResource(R.string.status_vpn_retry))
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun RunningCard(working: Boolean) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (working) colors.primaryContainer else colors.errorContainer,
            contentColor = if (working) colors.onPrimaryContainer else colors.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.status_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(if (working) R.string.status_working else R.string.status_abnormal),
                style = MaterialTheme.typography.headlineMedium,
            )
        }
    }
}

@Composable
private fun AutoActivationSummary(activation: ActivationState) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(
                if (activation.accessibilityEnabled) {
                    R.string.status_auto_activation_hint
                } else {
                    R.string.status_auto_activation_needs_accessibility
                },
            ),
        )
        val message = when (val session = activation.session) {
            ActivationSession.Idle -> null
            is ActivationSession.Driving -> stringResource(session.step.messageRes())
            ActivationSession.AwaitingDaemon -> stringResource(R.string.activation_waiting_eng)
            ActivationSession.Done -> stringResource(R.string.activation_done)
            is ActivationSession.Failed -> session.message
        }
        message?.let {
            Text(
                text = it,
                color = if (activation.session is ActivationSession.Failed) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

@Composable
private fun ManualStart(onCopy: () -> Unit, onOpenEngineerMode: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.status_manual_hint))
        SelectionContainer {
            Text(
                text = Endpoints.ENGINEER_DAEMON_COMMAND,
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = FontFamily.Monospace,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onCopy) { Text(stringResource(R.string.copy_command)) }
            OutlinedButton(onClick = onOpenEngineerMode) { Text(stringResource(R.string.status_open_engineer_mode)) }
        }
    }
}
