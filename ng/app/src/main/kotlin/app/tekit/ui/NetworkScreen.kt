package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tekit.R
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnState

/** VPN start/stop with the system consent dialog, the kernel reload state and the panel entries. */
@Composable
internal fun NetworkScreen(
    vpnState: VpnState,
    kernelReload: KernelReloadState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReload: () -> Unit,
    onOpenPanel: () -> Unit,
    onEditConfig: () -> Unit,
) {
    val active = vpnState is VpnState.Starting || vpnState is VpnState.Running
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SettingsSection("VPN") {
                SettingRow(
                    title = vpnStateLabel(vpnState),
                    supporting = (vpnState as? VpnState.Failed)?.message,
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onStart,
                        enabled = !active,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("启动 VPN")
                    }
                    OutlinedButton(
                        onClick = onStop,
                        enabled = active,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("停止 VPN")
                    }
                }
                Text(
                    text = "启动前会请求系统 VPN 授权。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        if (vpnState is VpnState.Running) {
            item {
                SettingsSection("网络面板") {
                    SettingRow(title = "控制器", supporting = vpnState.controller)
                    SettingRow(title = "密钥", supporting = vpnState.secret)
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = onOpenPanel,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.proxy_panel))
                        }
                        OutlinedButton(
                            onClick = onEditConfig,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.proxy_edit_config))
                        }
                    }
                }
            }
        }
        item {
            SettingsSection("内核") {
                SettingRow(
                    title = kernelReloadLabel(kernelReload),
                    supporting = (kernelReload as? KernelReloadState.Failed)?.message,
                )
                OutlinedButton(
                    onClick = onReload,
                    enabled = vpnState is VpnState.Running && kernelReload !is KernelReloadState.Running,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text("重新加载内核")
                }
            }
        }
    }
}
