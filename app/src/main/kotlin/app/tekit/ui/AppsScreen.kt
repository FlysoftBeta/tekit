package app.tekit.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.state.AppConfig

/** The managed apps; each row holds the keep-running choice and the uninstall action. */
@Composable
internal fun AppsScreen(
    snapshot: ProductRuntime.Snapshot,
    busy: Boolean,
    onUninstall: (String) -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onOpenStatus: () -> Unit,
) {
    val packages = snapshot.state.managedApps
    val alwaysRun = snapshot.state.config.alwaysRunApps
    val factsByPackage = rememberInstalledAppFacts(packages, snapshot.lastInstallMessage)
    var confirmUninstall by remember { mutableStateOf<String?>(null) }
    PageContent {
        DaemonNotice(snapshot.daemonConnected, onOpenStatus)
        if (packages.isEmpty()) {
            EmptyApps()
        } else {
            SettingsSection(stringResource(R.string.apps_managed_title, packages.size)) {
                packages.forEach { packageName ->
                    ManagedAppRow(
                        packageName = packageName,
                        facts = factsByPackage[packageName],
                        alwaysRun = packageName in alwaysRun,
                        busy = busy,
                        connected = snapshot.daemonConnected,
                        onAlwaysRun = { enabled ->
                            onUpdateConfig { current ->
                                val others = current.alwaysRunApps.filterNot { it == packageName }
                                current.copy(
                                    alwaysRunApps = if (enabled) others + packageName else others,
                                )
                            }
                        },
                        onUninstall = { confirmUninstall = packageName },
                    )
                }
            }
            Hint(
                text = stringResource(R.string.apps_always_run_summary),
                modifier = Modifier.padding(horizontal = Spacing.XSmall),
            )
        }
        snapshot.lastInstallMessage?.let { message ->
            Hint(
                text = stringResource(R.string.apps_last_install, message),
                modifier = Modifier.padding(horizontal = Spacing.XSmall),
            )
        }
    }
    confirmUninstall?.let { packageName ->
        val label = factsByPackage[packageName]?.label ?: packageName
        ConfirmDialog(
            title = stringResource(R.string.apps_uninstall_title, label),
            text = stringResource(R.string.apps_uninstall_text, label, packageName),
            confirmLabel = stringResource(R.string.apps_uninstall),
            destructive = true,
            onConfirm = {
                confirmUninstall = null
                onUninstall(packageName)
            },
            onDismiss = { confirmUninstall = null },
        )
    }
}

/** The install action of the Apps top bar; it shows the running operation instead while [busy]. */
@Composable
internal fun InstallAction(enabled: Boolean, busy: Boolean, onInstall: () -> Unit) {
    if (busy) {
        CircularProgressIndicator(Modifier.size(Spacing.Large), strokeWidth = 2.dp)
    } else {
        Button(onClick = onInstall, enabled = enabled) {
            ButtonIcon(TekitIcons.Add)
            Text(stringResource(R.string.action_install_apk))
        }
    }
    Spacer(Modifier.width(Spacing.Medium))
}

@Composable
private fun ManagedAppRow(
    packageName: String,
    facts: InstalledAppFacts?,
    alwaysRun: Boolean,
    busy: Boolean,
    connected: Boolean,
    onAlwaysRun: (Boolean) -> Unit,
    onUninstall: () -> Unit,
) {
    SettingsItem(
        title = facts?.label ?: packageName,
        summary = when {
            facts == null -> stringResource(R.string.apps_reading)
            facts.installed -> stringResource(
                R.string.apps_package_version,
                facts.packageName,
                facts.version.orEmpty(),
            )
            else -> stringResource(R.string.apps_not_installed)
        },
        leading = { ManagedAppIcon(facts?.icon) },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = alwaysRun,
                    onClick = { onAlwaysRun(!alwaysRun) },
                    label = { Text(stringResource(R.string.apps_always_run)) },
                    leadingIcon = if (alwaysRun) {
                        {
                            Icon(
                                imageVector = TekitIcons.Check,
                                contentDescription = null,
                                modifier = Modifier.size(Spacing.IconSmall),
                            )
                        }
                    } else {
                        null
                    },
                )
                IconButton(onClick = onUninstall, enabled = connected && !busy) {
                    Icon(
                        imageVector = TekitIcons.Delete,
                        contentDescription = stringResource(R.string.apps_uninstall),
                    )
                }
            }
        },
    )
}

@Composable
private fun EmptyApps() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = TekitIcons.Apps,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(R.string.apps_empty),
            modifier = Modifier.padding(top = Spacing.Medium, bottom = Spacing.XSmall),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.apps_empty_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}
