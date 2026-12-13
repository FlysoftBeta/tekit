package app.tekit.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import app.tekit.DaemonCommand
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.state.AppConfig

/** Everything about the daemon process: activation, the running session and stopping it. */
@Composable
internal fun DaemonScreen(
    snapshot: ProductRuntime.Snapshot,
    busy: Boolean,
    activation: ActivationUi,
    onActivate: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onStopDaemon: () -> Unit,
) {
    val connected = snapshot.daemonConnected
    var confirmStop by remember { mutableStateOf(false) }
    PageContent(
        secondary = {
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
                if (connected) R.string.state_connected else R.string.state_disconnected,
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
                summary = stringResource(R.string.activation_service_summary),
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
            SettingsItem(
                title = stringResource(R.string.activation_manual),
                summary = stringResource(R.string.activation_manual_script, DaemonCommand.SCRIPT_PATH),
                icon = TekitIcons.Terminal,
            )
            SectionRow {
                SelectionContainer {
                    Text(
                        text = DaemonCommand.command(),
                        modifier = Modifier.fillMaxWidth(),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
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
                label = stringResource(R.string.session_daemon_version),
                value = status.daemonVersionCode.toString(),
            )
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
