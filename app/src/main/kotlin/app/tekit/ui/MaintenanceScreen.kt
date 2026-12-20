package app.tekit.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.primary.LogCaptureState
import app.tekit.primary.PrimarySnapshot
import app.tekit.R
import app.tekit.state.CompanionSetupIntent

/** tekit itself: its services, diagnostics, updates, setup retry and removal. */
@Composable
internal fun MaintenanceScreen(
    snapshot: PrimarySnapshot,
    issue: StatusIssue?,
    logs: LogCaptureState,
    busy: Boolean,
    onOpenStatus: () -> Unit,
    onOpenLogs: () -> Unit,
    onPickUpdate: () -> Unit,
    onRemoveCompanion: () -> Unit,
    onRetryCompanionSetup: () -> Unit,
    onDeleteManagedProfile: () -> Unit,
) {
    val context = LocalContext.current
    val connected = snapshot.daemonReady
    val setupIntent = snapshot.state.companionSetupIntent
    var pendingRemoval by remember(snapshot.daemonGeneration) { mutableStateOf<RemovalAction?>(null) }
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
            SettingsSection("域外 Companion") {
                LinkItem(
                    title = when (setupIntent) {
                        CompanionSetupIntent.MANUAL_ONLY -> "重新设置域外 Companion"
                        CompanionSetupIntent.PENDING -> "重试域外 Companion 设置"
                        CompanionSetupIntent.DONE -> "重新设置域外 Companion"
                    },
                    summary = when (setupIntent) {
                        CompanionSetupIntent.MANUAL_ONLY -> "自动设置已停用；可手动安装或配置域外 Companion"
                        CompanionSetupIntent.PENDING -> "域外 Companion 设置未完成；重新发起设置"
                        CompanionSetupIntent.DONE -> "域外 Companion 被外部移除或需要重新配置时使用；不会自动重建"
                    },
                    icon = TekitIcons.Update,
                    enabled = snapshot.daemonAttached && !busy,
                    onClick = onRetryCompanionSetup,
                )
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
