package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.tekit.DaemonCommand
import app.tekit.ProductRuntime
import app.tekit.vpn.VpnState

/** Daemon, VPN, permissions, activation and the last error on one scrolling screen. */
@Composable
internal fun StatusScreen(
    snapshot: ProductRuntime.Snapshot,
    vpnState: VpnState,
    activationMessage: String?,
    activationRunning: Boolean,
    accessibilityConnected: Boolean,
    onActivate: () -> Unit,
    onRefresh: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRepair: () -> Unit,
) {
    val context = LocalContext.current
    val version = remember(context) { appVersion(context) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { DaemonCard(snapshot = snapshot, version = version) }
        item {
            SettingsSection("网络") {
                SettingRow(
                    title = "VPN",
                    supporting = (vpnState as? VpnState.Failed)?.message,
                    trailing = { Text(vpnStateLabel(vpnState), style = MaterialTheme.typography.bodyMedium) },
                )
            }
        }
        item { PermissionsSection(snapshot) }
        item {
            ActivationSection(
                snapshot = snapshot,
                activationMessage = activationMessage,
                activationRunning = activationRunning,
                accessibilityConnected = accessibilityConnected,
                onActivate = onActivate,
                onRefresh = onRefresh,
                onOpenAccessibility = onOpenAccessibility,
                onRepair = onRepair,
            )
        }
        item {
            SettingsSection("最后错误") {
                Text(
                    text = snapshot.lastError ?: "无",
                    color = if (snapshot.lastError == null) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun DaemonCard(snapshot: ProductRuntime.Snapshot, version: String) {
    val connected = snapshot.daemonConnected
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (connected) colors.primaryContainer else colors.errorContainer,
            contentColor = if (connected) colors.onPrimaryContainer else colors.onErrorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("tekit ng", style = MaterialTheme.typography.labelLarge)
            Text(
                text = if (connected) "Daemon 已连接" else "Daemon 未连接",
                style = MaterialTheme.typography.headlineSmall,
            )
            val status = snapshot.daemonStatus
            if (status != null) {
                Text(
                    text = "版本 ${status.daemonVersionCode} · 协议 ${status.protocolVersion} · " +
                        "pid ${status.pid} · uid ${status.uid} · ${status.state}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(text = snapshot.statusText, style = MaterialTheme.typography.bodySmall)
            status?.lastError?.let { lastError ->
                Text(text = lastError, style = MaterialTheme.typography.bodySmall)
            }
            Text(text = "App 版本 $version", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun PermissionsSection(snapshot: ProductRuntime.Snapshot) {
    val permissions = snapshot.permissions
    SettingsSection("权限") {
        SettingRow(
            title = "无障碍",
            supporting = "工程模式激活所需的系统权限",
            trailing = { StatusValue(permissions?.accessibility) },
        )
        SettingRow(
            title = "VPN AppOp",
            trailing = { StatusValue(permissions?.vpnAppOp) },
        )
        SettingRow(
            title = "始终开启 VPN",
            trailing = { StatusValue(permissions?.alwaysOnVpn) },
        )
        SettingRow(
            title = "锁定模式",
            trailing = { StatusValue(permissions?.lockdown) },
        )
        if (permissions == null) {
            Text(
                text = if (snapshot.daemonConnected) "daemon 尚未返回权限状态" else "连接 daemon 后读取",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun ActivationSection(
    snapshot: ProductRuntime.Snapshot,
    activationMessage: String?,
    activationRunning: Boolean,
    accessibilityConnected: Boolean,
    onActivate: () -> Unit,
    onRefresh: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRepair: () -> Unit,
) {
    SettingsSection("daemon 激活") {
        SettingRow(
            title = "激活服务",
            supporting = if (accessibilityConnected) "无障碍服务已连接" else "无障碍服务未连接",
            trailing = { StatusValue(accessibilityConnected, "已连接", "未连接") },
        )
        SettingRow(
            title = "自动激活",
            supporting = "App 回到前台时尝试一次",
            trailing = {
                StatusValue(snapshot.state.config.autoActivation, "已开启", "已关闭")
            },
        )
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("手动命令", style = MaterialTheme.typography.bodyLarge)
            SelectionContainer {
                Text(
                    text = DaemonCommand.command(),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = "脚本位置：${DaemonCommand.SCRIPT_PATH}（激活时写入）",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (activationRunning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(
                text = "激活：${activationMessage ?: "空闲"}",
                style = MaterialTheme.typography.bodyMedium,
            )
            FilledTonalButton(
                onClick = onActivate,
                enabled = !snapshot.daemonConnected && !activationRunning,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("激活 daemon")
            }
            OutlinedButton(
                onClick = onRefresh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("刷新状态")
            }
            OutlinedButton(
                onClick = onRepair,
                enabled = snapshot.daemonConnected,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("修复权限")
            }
            TextButton(
                onClick = onOpenAccessibility,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("打开无障碍设置")
            }
        }
    }
}
