package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tekit.DensityPercent
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.TeardownStep
import app.tekit.state.AppConfig
import app.tekit.state.LocalPolicyConfig

/** Policy switches, always-run apps, display density, self update, daemon stop and teardown. */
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
    val config = snapshot.state.config
    val factsByPackage = rememberInstalledAppFacts(snapshot.state.managedApps)
    var confirmStop by remember { mutableStateOf(false) }
    var confirmTeardown by remember { mutableStateOf(false) }
    val connected = snapshot.daemonConnected
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SettingsSection("策略") {
                SettingRow(
                    title = "USB 调试",
                    supporting = "允许通过 USB 调试连接",
                    trailing = {
                        Switch(
                            checked = config.usbDebugging,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(usbDebugging = checked) }
                            },
                        )
                    },
                )
                SettingRow(
                    title = "允许 DocumentsUI",
                    supporting = "允许系统文件选择器访问",
                    trailing = {
                        Switch(
                            checked = config.allowDocumentsUi,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(allowDocumentsUi = checked) }
                            },
                        )
                    },
                )
                SettingRow(
                    title = "允许蓝牙",
                    trailing = {
                        Switch(
                            checked = config.allowBluetooth,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(allowBluetooth = checked) }
                            },
                        )
                    },
                )
                SettingRow(
                    title = "阻止 VPN 确认框",
                    supporting = "由 daemon 处理 VPN 授权",
                    trailing = {
                        Switch(
                            checked = config.blockVpnConsent,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(blockVpnConsent = checked) }
                            },
                        )
                    },
                )
                SettingRow(
                    title = stringResource(R.string.system_local_admin),
                    supporting = stringResource(R.string.system_local_admin_summary),
                    onClick = onLocalAdmin,
                    trailing = { Text("›") },
                )
            }
        }
        item {
            SettingsSection("网络策略") {
                SettingRow(
                    title = stringResource(R.string.system_find_process),
                    supporting = stringResource(R.string.system_find_process_summary),
                    trailing = {
                        Switch(
                            checked = config.findProcess,
                            onCheckedChange = onFindProcessChange,
                        )
                    },
                )
                SettingRow(
                    title = stringResource(R.string.system_block_telemetry),
                    supporting = stringResource(R.string.system_block_telemetry_summary),
                    trailing = {
                        Switch(
                            checked = config.blockTelemetry,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(blockTelemetry = checked) }
                            },
                        )
                    },
                )
                SettingRow(
                    title = stringResource(R.string.system_local_policy),
                    supporting = stringResource(R.string.system_local_policy_summary),
                    trailing = {
                        Switch(
                            checked = config.useLocalPolicy,
                            onCheckedChange = { checked ->
                                onUpdateConfig { it.copy(useLocalPolicy = checked) }
                            },
                        )
                    },
                )
                if (config.useLocalPolicy) {
                    LocalPolicyToggle.entries.forEach { toggle ->
                        SettingRow(
                            title = stringResource(toggle.label),
                            trailing = {
                                Switch(
                                    checked = toggle.read(config.localPolicy),
                                    onCheckedChange = { checked ->
                                        onUpdateConfig { current ->
                                            current.copy(
                                                localPolicy = toggle.write(
                                                    current.localPolicy,
                                                    checked,
                                                ),
                                            )
                                        }
                                    },
                                )
                            },
                        )
                    }
                }
            }
        }
        item {
            SettingsSection("日志") {
                val logConfig = config.logCollect
                val state = when {
                    !logConfig.enabled -> "已关闭"
                    logsCollecting -> "采集中"
                    else -> "已启用，等待 daemon"
                }
                SettingRow(
                    title = "日志收集",
                    supporting = "$state · $logItemCount 条",
                    onClick = onLogCollect,
                    trailing = { Text("›") },
                )
            }
        }
        item {
            SettingsSection("始终运行的应用") {
                val packages = snapshot.state.managedApps
                if (packages.isEmpty()) {
                    Text(
                        text = "暂无托管应用",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                    )
                } else {
                    val alwaysRun = config.alwaysRunApps.toSet()
                    packages.forEach { packageName ->
                        SettingRow(
                            title = factsByPackage[packageName]?.label ?: packageName,
                            supporting = packageName,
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
        }
        item {
            SettingsSection("显示密度") {
                val percent = densityPercent
                val label = when {
                    !connected -> "—"
                    percent != null -> "$percent%"
                    densityLoading -> "…"
                    densityUnavailable -> "暂不可用"
                    else -> "…"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = { onDensityAdjust(-DENSITY_STEP) },
                        enabled = !busy && percent != null && percent > DensityPercent.MIN,
                    ) {
                        Text("-$DENSITY_STEP%")
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = { onDensityAdjust(DENSITY_STEP) },
                        enabled = !busy && percent != null && percent < DensityPercent.MAX,
                    ) {
                        Text("+$DENSITY_STEP%")
                    }
                }
                Button(
                    onClick = onDensityApply,
                    enabled = connected && !busy && (percent != null || densityUnavailable),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text("应用")
                }
                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Hint("按基准 dpi 的百分比调整；应用后 10 秒内确认，否则自动恢复。")
                }
            }
        }
        item {
            SettingsSection("自更新") {
                Text(
                    text = updateSummary(snapshot),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                Button(
                    onClick = onPickUpdate,
                    enabled = connected && !busy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text("安装更新包")
                }
                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Hint("选择 app.tekit 的 APK，由 daemon 完成替换；失败记录会保留并在下次启动时结算。")
                }
            }
        }
        item {
            SettingsSection("Daemon") {
                Button(
                    onClick = { confirmStop = true },
                    enabled = connected && !busy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text("停止 Daemon")
                }
                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Hint("停止后需要重新激活才能继续使用 daemon。")
                }
            }
        }
        item {
            SettingsSection("teardown") {
                Text(
                    text = "移除托管应用、MDM 记录与 tekit 自身，此操作不可撤销。",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                Button(
                    onClick = { confirmTeardown = true },
                    enabled = connected && !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text("卸载 tekit")
                }
                snapshot.lastTeardownMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
    if (confirmStop) {
        ConfirmDialog(
            title = "停止 Daemon",
            text = "停止后需要重新激活才能继续使用 daemon。确定停止？",
            confirmLabel = "停止",
            onConfirm = {
                confirmStop = false
                onStopDaemon()
            },
            onDismiss = { confirmStop = false },
        )
    }
    if (confirmTeardown) {
        val steps = TeardownStep.entries.joinToString("\n") { "• ${teardownStepLabel(it)}" }
        val apps = snapshot.state.managedApps
        val managedApps = if (apps.isEmpty()) "（无）" else apps.joinToString("\n") { "• $it" }
        ConfirmDialog(
            title = "卸载 tekit",
            text = "将执行以下步骤：\n$steps\n\n托管应用：\n$managedApps\n\n" +
                "tekit 会移除自己的设置与 MDM 行，然后卸载自身。此操作不可撤销，确定继续？",
            confirmLabel = "卸载",
            destructive = true,
            onConfirm = {
                confirmTeardown = false
                onTeardown()
            },
            onDismiss = { confirmTeardown = false },
        )
    }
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
