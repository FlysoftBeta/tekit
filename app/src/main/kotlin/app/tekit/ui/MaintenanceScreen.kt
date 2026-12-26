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

/** tekit itself: its services, diagnostics, updates, suspension and removal. */
@Composable
internal fun MaintenanceScreen(
    snapshot: ProductRuntime.Snapshot,
    issue: StatusIssue?,
    logs: ProductRuntime.LogsState,
    busy: Boolean,
    activationRunning: Boolean,
    onOpenStatus: () -> Unit,
    onOpenLogs: () -> Unit,
    onPickUpdate: () -> Unit,
    onDehydrate: () -> Unit,
    onTeardown: () -> Unit,
) {
    val context = LocalContext.current
    val connected = snapshot.daemonConnected
    var showUninstall by remember { mutableStateOf(false) }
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
            DehydrateSection(snapshot, busy, activationRunning, onDehydrate)
            SettingsSection(stringResource(R.string.maintenance_remove)) {
                LinkItem(
                    title = stringResource(R.string.maintenance_teardown),
                    summary = stringResource(R.string.maintenance_teardown_warning),
                    icon = TekitIcons.Delete,
                    destructive = true,
                    enabled = !busy,
                    onClick = { showUninstall = true },
                )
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
    if (showUninstall) {
        UninstallDialog(
            snapshot = snapshot,
            busy = busy,
            onTeardown = onTeardown,
            onDismiss = { showUninstall = false },
        )
    }
}
