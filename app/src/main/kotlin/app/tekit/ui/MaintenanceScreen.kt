package app.tekit.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tekit.primary.CompanionOperation
import app.tekit.primary.LogCaptureState
import app.tekit.primary.PrimarySnapshot
import app.tekit.R

/** tekit itself: its services, diagnostics, updates, Companion setup and removal. */
@Composable
internal fun MaintenanceScreen(
    snapshot: PrimarySnapshot,
    issue: StatusIssue?,
    logs: LogCaptureState,
    busy: Boolean,
    companionOperation: CompanionOperation?,
    connectingCompanion: Boolean,
    onOpenStatus: () -> Unit,
    onOpenLogs: () -> Unit,
    onPickUpdate: () -> Unit,
    onRemoveCompanion: () -> Unit,
    onSetupCompanion: () -> Unit,
    onDeleteManagedProfile: () -> Unit,
) {
    val context = LocalContext.current
    val connected = snapshot.daemonReady
    val actionsBusy = busy || companionOperation != null
    var pendingRemoval by remember(snapshot.daemonGeneration, companionOperation) {
        mutableStateOf<RemovalAction?>(null)
    }
    PageContent(
        header = { DaemonNotice(connected, onOpenStatus) },
        secondary = {
            SettingsSection(stringResource(R.string.maintenance_update)) {
                SettingsItem(
                    title = stringResource(R.string.maintenance_version),
                    icon = TekitIcons.Info,
                    trailing = { ValueText(remember(context) { appVersion(context) }) },
                )
                LinkItem(
                    title = stringResource(R.string.maintenance_update_pick),
                    summary = stringResource(R.string.maintenance_update_hint),
                    icon = TekitIcons.Update,
                    enabled = connected && !actionsBusy && !snapshot.state.update.awaitingConfirmation,
                    onClick = onPickUpdate,
                )
                SectionRow { Hint(updateSummary(context, snapshot)) }
            }
            SettingsSection(stringResource(R.string.companion_setup_section)) {
                CompanionInstallationStatus(snapshot.state.companionInstalled)
                CompanionSetupItem(
                    installed = snapshot.state.companionInstalled,
                    operation = companionOperation,
                    daemonReady = connected,
                    busy = busy || connectingCompanion,
                    onSetup = onSetupCompanion,
                )
            }
            SettingsSection(stringResource(R.string.maintenance_remove)) {
                RemovalAction.entries.forEach { action ->
                    LinkItem(
                        title = action.title,
                        summary = action.summary,
                        icon = TekitIcons.Delete,
                        destructive = true,
                        enabled = action.available(connected, actionsBusy),
                        onClick = { pendingRemoval = action },
                    )
                }
                if (!connected) {
                    SectionRow {
                        Hint("移除操作需要连接 Daemon。也可在系统设置中卸载域外 Companion。")
                    }
                }
            }
        },
    ) {
        SettingsSection(stringResource(R.string.maintenance_diagnostics)) {
            StatusLink(issue, onOpenStatus)
            LinkItem(
                title = stringResource(R.string.logs_title),
                summary = stringResource(R.string.logs_summary),
                icon = TekitIcons.Logs,
                onClick = onOpenLogs,
                value = {
                    ValueText(logStateLabel(context, snapshot.state.config.logCollect, logs.collecting))
                },
            )
        }
    }
    pendingRemoval?.let { action ->
        RemovalDialog(
            action = action,
            busy = actionsBusy,
            onConfirm = {
                when (action) {
                    RemovalAction.REMOVE_COMPANION -> onRemoveCompanion()
                    RemovalAction.DELETE_MANAGED_PROFILE -> onDeleteManagedProfile()
                }
            },
            onDismiss = { pendingRemoval = null },
        )
    }
}

@Composable
internal fun CompanionInstallationStatus(installed: Boolean) {
    SettingsItem(
        title = stringResource(R.string.companion_installation_status),
        summary = stringResource(
            if (installed) R.string.companion_installation_confirmed else R.string.companion_installation_unconfirmed,
        ),
    )
}

@Composable
internal fun CompanionSetupItem(
    installed: Boolean,
    operation: CompanionOperation?,
    daemonReady: Boolean,
    busy: Boolean,
    onSetup: () -> Unit,
) {
    if (operation == null) {
        LinkItem(
            title = stringResource(
                if (installed) R.string.companion_reinstall_action else R.string.companion_install_action,
            ),
            summary = when {
                !daemonReady -> stringResource(R.string.msg_daemon_not_connected)
                installed -> stringResource(R.string.companion_reinstall_summary)
                else -> null
            },
            icon = TekitIcons.Update,
            enabled = daemonReady && !busy,
            onClick = onSetup,
        )
    } else {
        SettingsItem(
            title = stringResource(
                when (operation) {
                    CompanionOperation.SETUP -> R.string.companion_installing
                    CompanionOperation.REMOVE -> R.string.companion_removing
                },
            ),
            trailing = {
                CircularProgressIndicator(Modifier.size(Spacing.Large), strokeWidth = 2.dp)
            },
        )
    }
}
