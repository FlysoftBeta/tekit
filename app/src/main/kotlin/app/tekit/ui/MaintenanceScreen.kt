package app.tekit.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.state.AppConfig

/** tekit itself: its services, diagnostics, updates and removal. */
@Composable
internal fun MaintenanceScreen(
    snapshot: ProductRuntime.Snapshot,
    issue: StatusIssue?,
    logs: ProductRuntime.LogsState,
    busy: Boolean,
    onOpenStatus: () -> Unit,
    onOpenLogs: () -> Unit,
    onPickUpdate: () -> Unit,
    onRemoveCompanion: () -> Unit,
    onDeleteManagedProfile: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    val context = LocalContext.current
    val connected = snapshot.daemonConnected
    var pendingRemoval by remember { mutableStateOf<RemovalAction?>(null) }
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
                    enabled = connected && !busy,
                    onClick = onPickUpdate,
                )
                SectionRow { Hint(updateSummary(context, snapshot)) }
            }
            SettingsSection(stringResource(R.string.maintenance_remove)) {
                RemovalAction.entries.forEach { action ->
                    LinkItem(
                        title = action.title,
                        summary = action.summary,
                        icon = TekitIcons.Delete,
                        destructive = true,
                        enabled = action.available(connected, busy),
                        onClick = { pendingRemoval = action },
                    )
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
            SwitchItem(
                title = stringResource(R.string.maintenance_ai_key_toast),
                summary = stringResource(R.string.maintenance_ai_key_toast_summary),
                icon = TekitIcons.Info,
                checked = snapshot.state.config.aiKeyToast,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(aiKeyToast = checked) } },
            )
        }
    }
    pendingRemoval?.let { action ->
        RemovalDialog(
            action = action,
            busy = busy,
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
