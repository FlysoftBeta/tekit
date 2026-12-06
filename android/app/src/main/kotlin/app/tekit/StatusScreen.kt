package app.tekit

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.activation.ActivationStep
import app.tekit.protocol.Endpoints
import app.tekit.ui.SectionCard
import app.tekit.ui.labelRes
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.launch

/**
 * The running state on one card. While something is wrong, a card for each broken area follows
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
    val open = rememberSettingsLauncher(gate)
    val connected = connection.connected
    val complete = !connected || connection.status == null || connection.status?.rootd != null
    val vpnOk = vpnState is VpnState.Running || vpnState is VpnState.Starting
    val permissionsOk = permission.snapshot?.satisfied == true && permission.error == null
    val working = permissionsOk && connected && complete && vpnOk
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = CONTENT_WIDTH).fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RunningCard(
                working = working,
                permissionsOk = permissionsOk,
                connected = connected,
                complete = complete,
                vpnState = vpnState,
                checkError = permission.error?.message,
            )
            if (!working) {
                if (!permissionsOk) PermissionCard(snapshot = permission.snapshot, open = open)
                if (!connected) {
                    ActivationCard(
                        activation = activation,
                        onActivate = { EngineerModeActivation.start(context) },
                        onOpenEngineerMode = { EngineerModeActivation.openEngineerMode(context) },
                    )
                }
                if (!vpnOk) {
                    VpnCard(
                        state = vpnState,
                        onStart = {
                            val consent = PermissionChecks.vpnConsent(context)
                            if (consent != null) {
                                open(consent)
                            } else {
                                VpnController.start(context)
                                gate.refresh()
                            }
                        },
                    )
                }
            }
        }
    }
}

private val CONTENT_WIDTH = 720.dp

@Composable
private fun RunningCard(
    working: Boolean,
    permissionsOk: Boolean,
    connected: Boolean,
    complete: Boolean,
    vpnState: VpnState,
    checkError: String?,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (working) colors.secondaryContainer else colors.errorContainer,
            contentColor = if (working) colors.onSecondaryContainer else colors.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.status_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(if (working) R.string.status_working else R.string.status_abnormal),
                style = MaterialTheme.typography.headlineSmall,
            )
            StatusLine(
                stringResource(R.string.status_permissions_title),
                stringResource(if (permissionsOk) R.string.status_permissions_ok else R.string.status_permissions_missing),
            )
            StatusLine(
                stringResource(R.string.status_daemon_title),
                stringResource(
                    when {
                        !connected -> R.string.status_daemon_disconnected
                        !complete -> R.string.status_daemon_incomplete
                        else -> R.string.status_daemon_connected
                    },
                ),
            )
            StatusLine(stringResource(R.string.status_vpn_title), stringResource(vpnState.labelRes()))
            checkError?.let { Text(stringResource(R.string.status_check_error, it), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    Row {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Daemon state, the automatic activation and the manual start, in three parts. */
@Composable
private fun ActivationCard(
    activation: ActivationState,
    onActivate: () -> Unit,
    onOpenEngineerMode: () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    SectionCard(stringResource(R.string.status_activation_title)) {
        Part(stringResource(R.string.status_daemon_title)) {
            Text(
                text = stringResource(R.string.status_daemon_disconnected),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        HorizontalDivider()
        Part(stringResource(R.string.status_auto_activation)) {
            Text(
                text = stringResource(
                    if (activation.accessibilityEnabled) {
                        R.string.status_auto_activation_hint
                    } else {
                        R.string.status_auto_activation_needs_accessibility
                    },
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            activation.message?.let { message ->
                Text(
                    text = message,
                    color = if (activation.step == ActivationStep.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Button(onClick = onActivate, enabled = activation.accessibilityEnabled && !activation.running) {
                Text(stringResource(R.string.activation_start))
            }
        }
        HorizontalDivider()
        Part(stringResource(R.string.status_manual_title)) {
            Text(
                text = stringResource(R.string.status_manual_hint),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            SelectionContainer {
                Text(
                    text = Endpoints.ENGINEER_DAEMON_COMMAND,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val command = Endpoints.ENGINEER_DAEMON_COMMAND
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(command, command)))
                        }
                    },
                ) {
                    Text(stringResource(R.string.copy_command))
                }
                OutlinedButton(onClick = onOpenEngineerMode) {
                    Text(stringResource(R.string.status_open_engineer_mode))
                }
            }
        }
    }
}

@Composable
private fun Part(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        content()
    }
}

private val ActivationState.running: Boolean
    get() = waitingForDaemon || step in RUNNING_STEPS

private val RUNNING_STEPS = setOf(
    ActivationStep.OPENING_ENGINEER_MODE,
    ActivationStep.DEBUG_LOG,
    ActivationStep.ADB_SHELL,
    ActivationStep.COMMAND,
)

@Composable
private fun VpnCard(state: VpnState, onStart: () -> Unit) {
    SectionCard(stringResource(R.string.status_vpn_title)) {
        Text(
            text = stringResource(state.labelRes()),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        (state as? VpnState.Failed)?.let { failure ->
            Text(
                text = failure.message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (state is VpnState.Failed || state is VpnState.Stopped) {
            Button(onClick = onStart) {
                Text(stringResource(R.string.status_vpn_retry))
            }
        }
    }
}
