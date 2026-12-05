package app.tekit

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
 * Everything tekit needs to work, on one page: the four permissions, the daemon and its activation,
 * and the VPN. The overview says whether all of them hold; each card carries its own fix.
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
    val rootdPresent = connection.status == null || connection.status?.rootd != null
    val vpnOk = vpnState is VpnState.Running || vpnState is VpnState.Starting
    val permissionsOk = permission.snapshot?.satisfied == true && permission.error == null
    val working = permissionsOk && connected && rootdPresent && vpnOk

    val overview: @Composable ColumnScope.() -> Unit = {
        OverviewCard(working = working, checking = permission.checking, onRecheck = gate::refresh)
        PermissionCard(snapshot = permission.snapshot, open = open)
    }
    val services: @Composable ColumnScope.() -> Unit = {
        DaemonCard(
            state = connection,
            activation = activation,
            checkError = permission.error?.message,
            onAccessibility = { EngineerModeActivation.openAccessibilitySettings(context) },
            onActivate = {
                EngineerModeActivation.refreshEnabled(context)
                EngineerModeActivation.start(context)
            },
        )
        VpnCard(
            state = vpnState,
            onRetry = {
                val consent = PermissionChecks.vpnConsent(context)
                if (consent != null) {
                    open(consent)
                } else {
                    VpnController.start(context)
                    gate.refresh()
                }
            },
        )
        ManualStartCard()
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= TWO_COLUMN_WIDTH
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            if (wide) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp), content = overview)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp), content = services)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    overview()
                    services()
                }
            }
        }
    }
}

private val TWO_COLUMN_WIDTH = 720.dp

@Composable
private fun OverviewCard(working: Boolean, checking: Boolean, onRecheck: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (working) colors.secondaryContainer else colors.errorContainer,
            contentColor = if (working) colors.onSecondaryContainer else colors.onErrorContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.status_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = stringResource(if (working) R.string.status_working else R.string.status_abnormal),
                    style = MaterialTheme.typography.headlineSmall,
                )
            }
            OutlinedButton(onClick = onRecheck, enabled = !checking) {
                Text(stringResource(R.string.gate_recheck))
            }
        }
    }
}

@Composable
private fun DaemonCard(
    state: SystemdState,
    activation: ActivationState,
    checkError: String?,
    onAccessibility: () -> Unit,
    onActivate: () -> Unit,
) {
    val status = state.status
    val connected = state.connected
    SectionCard(stringResource(R.string.status_daemon_title)) {
        Text(
            text = when {
                !connected -> stringResource(R.string.status_daemon_disconnected)
                status != null -> stringResource(R.string.status_daemon_uid, status.uid, status.pid)
                else -> stringResource(R.string.status_daemon_connected)
            },
            color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        if (connected && status != null) {
            val rootd = status.rootd
            Text(
                text = if (rootd != null) {
                    stringResource(R.string.status_rootd, rootd.pid, rootd.helpers.size)
                } else {
                    stringResource(R.string.status_rootd_missing)
                },
                color = if (rootd != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        checkError?.let { message ->
            Text(
                text = stringResource(R.string.status_daemon_error, message),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (connected) return@SectionCard
        Text(
            text = stringResource(R.string.status_daemon_hint),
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
        if (!activation.accessibilityEnabled) {
            Button(onClick = onAccessibility) {
                Text(stringResource(R.string.activation_enable_accessibility))
            }
        } else {
            Button(onClick = onActivate, enabled = !activation.running) {
                Text(
                    stringResource(
                        if (activation.step == ActivationStep.FAILED) {
                            R.string.activation_retry
                        } else {
                            R.string.activation_start
                        },
                    ),
                )
            }
        }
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
private fun VpnCard(state: VpnState, onRetry: () -> Unit) {
    SectionCard(stringResource(R.string.status_vpn_title)) {
        Text(
            text = stringResource(state.labelRes()),
            color = if (state is VpnState.Running) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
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
            Button(onClick = onRetry) {
                Text(stringResource(R.string.status_vpn_retry))
            }
        }
    }
}

@Composable
private fun ManualStartCard() {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    SectionCard(stringResource(R.string.status_manual_title)) {
        Text(
            text = stringResource(R.string.status_manual_hint),
            style = MaterialTheme.typography.bodyMedium,
        )
        SelectionContainer {
            Text(
                text = Endpoints.ENGINEER_DAEMON_COMMAND,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
        }
        TextButton(
            onClick = {
                scope.launch {
                    clipboard.setClipEntry(
                        ClipEntry(
                            ClipData.newPlainText(Endpoints.ENGINEER_DAEMON_COMMAND, Endpoints.ENGINEER_DAEMON_COMMAND),
                        ),
                    )
                }
            },
        ) {
            Text(stringResource(R.string.copy_command))
        }
        Text(
            text = stringResource(R.string.status_script_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
