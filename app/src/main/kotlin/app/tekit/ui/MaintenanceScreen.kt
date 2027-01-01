package app.tekit.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.BuildConfig
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.logs.LogsState
import app.tekit.state.AppConfig

/** tekit itself: its services, diagnostics, updates, suspension and removal. */
@Composable
internal fun MaintenanceScreen(
    snapshot: ProductRuntime.Snapshot,
    issue: StatusIssue?,
    logs: LogsState,
    updateMessage: String?,
    busy: Boolean,
    activationRunning: Boolean,
    onOpenStatus: () -> Unit,
    onOpenLogs: () -> Unit,
    onPickUpdate: () -> Unit,
    onDehydrate: () -> Unit,
    onOpenUninstall: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    val context = LocalContext.current
    val connected = snapshot.daemonConnected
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
                SectionRow { Hint(updateSummary(context, snapshot.state.update, updateMessage)) }
                if (BuildConfig.TEST_CACHE_CLEAR) TestCacheClearRow(busy)
            }
            SettingsSection(stringResource(R.string.maintenance_disable)) {
                PauseItem(snapshot, busy, activationRunning, onDehydrate)
                SwitchItem(
                    title = stringResource(R.string.maintenance_action_key_uninstall),
                    summary = stringResource(R.string.maintenance_action_key_uninstall_summary),
                    icon = TekitIcons.Power,
                    checked = snapshot.state.config.allowActionKeyUninstall,
                    enabled = !busy,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(allowActionKeyUninstall = checked) }
                    },
                )
                LinkItem(
                    title = stringResource(R.string.maintenance_teardown),
                    summary = stringResource(R.string.maintenance_teardown_warning),
                    icon = TekitIcons.Delete,
                    destructive = true,
                    enabled = !busy,
                    onClick = onOpenUninstall,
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
}
