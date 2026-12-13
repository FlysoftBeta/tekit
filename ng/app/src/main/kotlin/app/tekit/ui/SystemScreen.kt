package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import app.tekit.BuildConfig
import app.tekit.DensityPercent
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.TeardownStep
import app.tekit.state.AppConfig
import app.tekit.state.LocalPolicyConfig

/** Policy switches, activation, display, logs, always-run apps, self update and teardown. */
@Composable
internal fun SystemScreen(
    snapshot: ProductRuntime.Snapshot,
    busy: Boolean,
    densityPercent: Int?,
    densityUnavailable: Boolean,
    densityLoading: Boolean,
    onDensityAdjust: (Int) -> Unit,
    onDensityApply: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onFindProcessChange: (Boolean) -> Unit,
    onPickUpdate: () -> Unit,
    onTeardown: () -> Unit,
    onStopDaemon: () -> Unit,
    onLogCollect: () -> Unit,
    onLocalAdmin: () -> Unit,
    logItemCount: Int,
    logsCollecting: Boolean,
) {
    val context = LocalContext.current
    val config = snapshot.state.config
    val factsByPackage = rememberInstalledAppFacts(snapshot.state.managedApps)
    var confirmStop by remember { mutableStateOf(false) }
    var confirmTeardown by remember { mutableStateOf(false) }
    val connected = snapshot.daemonConnected
    val versionValue = stringResource(
        R.string.system_version_value,
        BuildConfig.VERSION_NAME,
        BuildConfig.VERSION_CODE,
    )
    val logState = when {
        !config.logCollect.enabled -> stringResource(R.string.log_state_disabled)
        logsCollecting -> stringResource(R.string.log_state_collecting)
        else -> stringResource(R.string.log_state_waiting)
    }
    val errorColor = MaterialTheme.colorScheme.error
    val policyTitle = stringResource(R.string.system_policy)
    val usbTitle = stringResource(R.string.system_usb)
    val usbSummary = stringResource(R.string.system_usb_summary)
    val documentsTitle = stringResource(R.string.system_documents_ui)
    val documentsSummary = stringResource(R.string.system_documents_ui_summary)
    val bluetoothTitle = stringResource(R.string.system_bluetooth)
    val bluetoothSummary = stringResource(R.string.system_bluetooth_summary)
    val blockVpnTitle = stringResource(R.string.system_block_vpn_consent)
    val blockVpnSummary = stringResource(R.string.system_block_vpn_consent_summary)
    val networkTitle = stringResource(R.string.system_network)
    val findProcessTitle = stringResource(R.string.system_find_process)
    val findProcessSummary = stringResource(R.string.system_find_process_summary)
    val telemetryTitle = stringResource(R.string.system_block_telemetry)
    val telemetrySummary = stringResource(R.string.system_block_telemetry_summary)
    val localPolicyTitle = stringResource(R.string.system_local_policy)
    val localPolicySummary = stringResource(R.string.system_local_policy_summary)
    val activationTitle = stringResource(R.string.system_activation)
    val autoActivationTitle = stringResource(R.string.system_auto_activation)
    val autoActivationSummary = stringResource(R.string.system_auto_activation_summary)
    val localAdminTitle = stringResource(R.string.system_local_admin)
    val localAdminSummary = stringResource(R.string.system_local_admin_summary)
    val stopDaemonTitle = stringResource(R.string.system_stop_daemon)
    val stopDaemonSummary = stringResource(R.string.system_stop_daemon_hint)
    val displayTitle = stringResource(R.string.system_display)
    val logsTitle = stringResource(R.string.system_logs)
    val logCollectTitle = stringResource(R.string.log_collect)
    val logCollectSummary = stringResource(R.string.log_collect_summary)
    val logCollectStateText = context.getString(R.string.log_collect_state, logState, logItemCount)
    val appsTitle = stringResource(R.string.system_apps)
    val alwaysRunEmpty = stringResource(R.string.always_run_apps_empty)
    val alwaysRunSummary = stringResource(R.string.always_run_apps_summary)
    val selfUpdateTitle = stringResource(R.string.system_self_update)
    val versionTitle = stringResource(R.string.system_version)
    val updatePickTitle = stringResource(R.string.system_update_pick)
    val updateHint = stringResource(R.string.system_update_hint)
    val uninstallTitle = stringResource(R.string.system_uninstall)
    val teardownWarning = stringResource(R.string.system_teardown_warning)
    SettingsPage {
        SettingsSection(policyTitle) {
            switchItem(
                title = usbTitle,
                summary = usbSummary,
                checked = config.usbDebugging,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(usbDebugging = checked) } },
            )
            switchItem(
                title = documentsTitle,
                summary = documentsSummary,
                checked = config.allowDocumentsUi,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(allowDocumentsUi = checked) } },
            )
            switchItem(
                title = bluetoothTitle,
                summary = bluetoothSummary,
                checked = config.allowBluetooth,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(allowBluetooth = checked) } },
            )
            switchItem(
                title = blockVpnTitle,
                summary = blockVpnSummary,
                checked = config.blockVpnConsent,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(blockVpnConsent = checked) } },
            )
        }
        SettingsSection(networkTitle) {
            switchItem(
                title = findProcessTitle,
                summary = findProcessSummary,
                checked = config.findProcess,
                onCheckedChange = onFindProcessChange,
            )
            switchItem(
                title = telemetryTitle,
                summary = telemetrySummary,
                checked = config.blockTelemetry,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(blockTelemetry = checked) } },
            )
            switchItem(
                title = localPolicyTitle,
                summary = localPolicySummary,
                checked = config.useLocalPolicy,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(useLocalPolicy = checked) } },
            )
            if (config.useLocalPolicy) {
                LocalPolicyToggle.entries.forEach { toggle ->
                    switchItem(
                        title = context.getString(toggle.label),
                        checked = toggle.read(config.localPolicy),
                        onCheckedChange = { checked ->
                            onUpdateConfig { current ->
                                current.copy(
                                    localPolicy = toggle.write(current.localPolicy, checked),
                                )
                            }
                        },
                        subordinate = true,
                    )
                }
            }
        }
        SettingsSection(activationTitle) {
            switchItem(
                title = autoActivationTitle,
                summary = autoActivationSummary,
                checked = config.autoActivation,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(autoActivation = checked) } },
            )
            item(
                title = localAdminTitle,
                summary = localAdminSummary,
                leading = { RowIcon(Icons.Outlined.AdminPanelSettings) },
                onClick = onLocalAdmin,
                trailing = { RowChevron() },
            )
            if (connected) {
                item(
                    title = stopDaemonTitle,
                    summary = stopDaemonSummary,
                    leading = { RowIcon(Icons.Outlined.PowerSettingsNew) },
                    onClick = if (!busy) ({ confirmStop = true }) else null,
                    trailing = { RowChevron() },
                )
            }
        }
        SettingsSection(displayTitle) {
            row {
                DensityControls(
                    busy = busy,
                    connected = connected,
                    percent = densityPercent,
                    unavailable = densityUnavailable,
                    loading = densityLoading,
                    onAdjust = onDensityAdjust,
                    onApply = onDensityApply,
                )
            }
        }
        SettingsSection(logsTitle) {
            item(
                title = logCollectTitle,
                summary = logCollectSummary + "\n" + logCollectStateText,
                leading = { RowIcon(Icons.AutoMirrored.Outlined.ReceiptLong) },
                onClick = onLogCollect,
                trailing = { RowChevron() },
            )
        }
        SettingsSection(appsTitle) {
            val packages = snapshot.state.managedApps
            if (packages.isEmpty()) {
                row {
                    Text(
                        text = alwaysRunEmpty,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Medium),
                    )
                }
            } else {
                row {
                    Hint(
                        text = alwaysRunSummary,
                        modifier = Modifier.padding(
                            horizontal = Spacing.Medium,
                            vertical = Spacing.Small,
                        ),
                    )
                }
                val alwaysRun = config.alwaysRunApps.toSet()
                packages.forEach { packageName ->
                    item(
                        title = factsByPackage[packageName]?.label ?: packageName,
                        summary = packageName,
                        leading = { ManagedAppIcon(factsByPackage[packageName]?.icon) },
                        trailing = {
                            Checkbox(
                                checked = packageName in alwaysRun,
                                onCheckedChange = { checked ->
                                    onUpdateConfig { current ->
                                        val next = if (checked) {
                                            current.alwaysRunApps.withPackage(packageName)
                                        } else {
                                            current.alwaysRunApps.filterNot { it == packageName }
                                        }
                                        current.copy(alwaysRunApps = next)
                                    }
                                },
                            )
                        },
                    )
                }
            }
        }
        SettingsSection(selfUpdateTitle) {
            item(
                title = versionTitle,
                summary = versionValue,
                leading = { RowIcon(Icons.Outlined.Info) },
            )
            item(
                title = updatePickTitle,
                summary = updateSummary(context, snapshot),
                leading = { RowIcon(Icons.Outlined.SystemUpdate) },
                onClick = if (connected && !busy) onPickUpdate else null,
                trailing = { RowChevron() },
            )
            row {
                Hint(
                    text = updateHint,
                    modifier = Modifier.padding(
                        horizontal = Spacing.Medium,
                        vertical = Spacing.Small,
                    ),
                )
            }
            item(
                title = uninstallTitle,
                summary = teardownWarning,
                titleColor = errorColor,
                leading = { RowIcon(Icons.Outlined.DeleteOutline, errorColor) },
                onClick = if (connected && !busy) ({ confirmTeardown = true }) else null,
                trailing = { RowChevron() },
            )
        }
    }
    if (confirmStop) {
        ConfirmDialog(
            title = stringResource(R.string.system_stop_daemon),
            text = stringResource(R.string.system_stop_daemon_confirm),
            confirmLabel = stringResource(R.string.system_stop_daemon_action),
            onConfirm = {
                confirmStop = false
                onStopDaemon()
            },
            onDismiss = { confirmStop = false },
        )
    }
    if (confirmTeardown) {
        val steps = TeardownStep.entries.joinToString("\n") {
            "• ${teardownStepLabel(context, it)}"
        }
        val apps = snapshot.state.managedApps
        val managedApps = if (apps.isEmpty()) {
            stringResource(R.string.system_teardown_none)
        } else {
            apps.joinToString("\n") { "• $it" }
        }
        ConfirmDialog(
            title = stringResource(R.string.system_teardown_title),
            text = stringResource(R.string.system_teardown_text, steps, managedApps),
            confirmLabel = stringResource(R.string.system_teardown_confirm),
            destructive = true,
            onConfirm = {
                confirmTeardown = false
                onTeardown()
            },
            onDismiss = { confirmTeardown = false },
        )
    }
}

@Composable
private fun DensityControls(
    busy: Boolean,
    connected: Boolean,
    percent: Int?,
    unavailable: Boolean,
    loading: Boolean,
    onAdjust: (Int) -> Unit,
    onApply: () -> Unit,
) {
    val label = when {
        !connected -> stringResource(R.string.system_density_dash)
        percent != null -> stringResource(R.string.system_density_value, percent)
        loading -> stringResource(R.string.system_density_loading)
        unavailable -> stringResource(R.string.system_density_unavailable)
        else -> stringResource(R.string.system_density_loading)
    }
    Column(
        modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
        verticalArrangement = Arrangement.spacedBy(Spacing.Small),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            OutlinedIconButton(
                onClick = { onAdjust(-DENSITY_STEP) },
                enabled = !busy && percent != null && percent > DensityPercent.MIN,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Remove,
                    contentDescription = stringResource(R.string.system_density_decrease),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
            OutlinedIconButton(
                onClick = { onAdjust(DENSITY_STEP) },
                enabled = !busy && percent != null && percent < DensityPercent.MAX,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = stringResource(R.string.system_density_increase),
                )
            }
        }
        FilledTonalButton(
            onClick = onApply,
            enabled = connected && !busy && (percent != null || unavailable),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                imageVector = Icons.Outlined.Check,
                contentDescription = null,
                modifier = Modifier.size(Spacing.IconSmall),
            )
            Spacer(Modifier.width(Spacing.Small))
            Text(stringResource(R.string.system_density_apply))
        }
        Hint(stringResource(R.string.system_density_summary))
    }
}

@Composable
private fun RowIcon(icon: ImageVector, tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(Spacing.IconMedium),
        tint = tint,
    )
}

@Composable
private fun RowChevron() {
    Icon(
        imageVector = Icons.Outlined.ChevronRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun List<String>.withPackage(packageName: String): List<String> =
    if (packageName in this) this else this + packageName

/** The five routes the local policy answers; the rewriter reads them per request. */
private enum class LocalPolicyToggle(
    val label: Int,
    val read: (LocalPolicyConfig) -> Boolean,
    val write: (LocalPolicyConfig, Boolean) -> LocalPolicyConfig,
) {
    TEA_MANAGE(
        R.string.local_policy_tea_manage,
        { it.teaManage },
        { config, enabled -> config.copy(teaManage = enabled) },
    ),
    USER_STRATEGY(
        R.string.local_policy_user_strategy,
        { it.userStrategy },
        { config, enabled -> config.copy(userStrategy = enabled) },
    ),
    DEV_STRATEGY(
        R.string.local_policy_dev_strategy,
        { it.devStrategy },
        { config, enabled -> config.copy(devStrategy = enabled) },
    ),
    WOB_SITE(
        R.string.local_policy_wob_site,
        { it.wobSite },
        { config, enabled -> config.copy(wobSite = enabled) },
    ),
    APP_SITE(
        R.string.local_policy_app_site,
        { it.appSite },
        { config, enabled -> config.copy(appSite = enabled) },
    ),
}

private const val DENSITY_STEP = 5
