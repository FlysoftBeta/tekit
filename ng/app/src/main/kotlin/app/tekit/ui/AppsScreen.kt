package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tekit.ProductRuntime

/** The managed apps, their install state and the per-row uninstall action. */
@Composable
internal fun AppsScreen(
    snapshot: ProductRuntime.Snapshot,
    busy: Boolean,
    onInstall: () -> Unit,
    onUninstall: (String) -> Unit,
) {
    val context = LocalContext.current
    val packages = snapshot.state.managedApps
    var confirmUninstall by remember { mutableStateOf<String?>(null) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("托管应用", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "选择 APK 后通过 daemon 安装",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Button(
                        onClick = onInstall,
                        enabled = snapshot.daemonConnected && !busy,
                    ) {
                        Text("安装 APK")
                    }
                }
            }
        }
        if (packages.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                    Text(
                        text = "暂无托管应用",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                    )
                }
            }
        } else {
            items(packages, key = { it }) { packageName ->
                val facts = remember(
                    packageName,
                    snapshot.state.managedApps,
                    snapshot.lastInstallMessage,
                ) {
                    installedAppFacts(context, packageName)
                }
                Card(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (facts.installed) facts.label else facts.packageName,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (facts.installed) {
                                    "${facts.packageName} ${facts.version}"
                                } else {
                                    "未安装"
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(
                            onClick = { confirmUninstall = packageName },
                            enabled = snapshot.daemonConnected && !busy,
                        ) {
                            Text("卸载", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
        snapshot.lastInstallMessage?.let { message ->
            item {
                Text(
                    text = "最近安装：$message",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
    confirmUninstall?.let { packageName ->
        val facts = remember(packageName) { installedAppFacts(context, packageName) }
        ConfirmDialog(
            title = "卸载 ${facts.label}",
            text = "将从设备移除 ${facts.label}（${facts.packageName}），并删除对应的 MDM 记录。",
            confirmLabel = "卸载",
            destructive = true,
            onConfirm = {
                confirmUninstall = null
                onUninstall(packageName)
            },
            onDismiss = { confirmUninstall = null },
        )
    }
}
