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
import app.tekit.protocol.TeardownStep

/** tekit itself: its services, diagnostics, updates and removal. */
@Composable
internal fun MaintenanceScreen(
    snapshot: ProductRuntime.Snapshot,
    logs: ProductRuntime.LogsState,
    busy: Boolean,
    onOpenDaemon: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenLogs: () -> Unit,
    onPickUpdate: () -> Unit,
    onTeardown: () -> Unit,
) {
    val context = LocalContext.current
    val connected = snapshot.daemonConnected
    var confirmTeardown by remember { mutableStateOf(false) }
    PageContent(
        header = { DaemonNotice(connected, onOpenDaemon) },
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
                LinkItem(
                    title = stringResource(R.string.maintenance_teardown),
                    summary = stringResource(R.string.maintenance_teardown_warning),
                    icon = TekitIcons.Delete,
                    destructive = true,
                    enabled = connected && !busy,
                    onClick = { confirmTeardown = true },
                )
            }
        },
    ) {
        SettingsSection(stringResource(R.string.maintenance_services)) {
            LinkItem(
                title = stringResource(R.string.daemon_title),
                summary = stringResource(R.string.daemon_page_summary),
                icon = TekitIcons.Daemon,
                onClick = onOpenDaemon,
                value = {
                    StatusValue(
                        ok = connected,
                        okText = stringResource(R.string.state_connected),
                        problemText = stringResource(R.string.state_disconnected),
                    )
                },
            )
            LinkItem(
                title = stringResource(R.string.permissions_title),
                summary = stringResource(R.string.permissions_summary),
                icon = TekitIcons.Lock,
                onClick = onOpenPermissions,
                value = { PermissionsValue(snapshot.permissions) },
            )
        }
        SettingsSection(stringResource(R.string.maintenance_diagnostics)) {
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
    if (confirmTeardown) {
        val steps = TeardownStep.entries.joinToString("\n") { "• ${teardownStepLabel(context, it)}" }
        val apps = snapshot.state.managedApps
        ConfirmDialog(
            title = stringResource(R.string.maintenance_teardown),
            text = stringResource(
                R.string.maintenance_teardown_text,
                steps,
                if (apps.isEmpty()) {
                    stringResource(R.string.maintenance_teardown_none)
                } else {
                    apps.joinToString("\n") { "• $it" }
                },
            ),
            confirmLabel = stringResource(R.string.maintenance_teardown_confirm),
            destructive = true,
            onConfirm = {
                confirmTeardown = false
                onTeardown()
            },
            onDismiss = { confirmTeardown = false },
        )
    }
}
