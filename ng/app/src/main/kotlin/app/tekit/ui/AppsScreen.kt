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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tekit.ProductRuntime
import app.tekit.R

/** The managed apps with their install state and the per-row uninstall action. */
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
    val factsByPackage = rememberInstalledAppFacts(packages, snapshot.lastInstallMessage)
    val connected = snapshot.daemonConnected
    val installedTitle = stringResource(R.string.apps_installed_title)
    val reading = stringResource(R.string.apps_reading)
    val notInstalled = stringResource(R.string.apps_not_installed)
    SettingsPage {
        SectionCard(title = stringResource(R.string.apps_managed_title)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Spacing.XSmall),
                ) {
                    Text(
                        text = stringResource(R.string.apps_managed_count, packages.size),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = stringResource(R.string.apps_managed_summary),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                FilledTonalButton(onClick = onInstall, enabled = connected && !busy) {
                    Icon(
                        imageVector = Icons.Outlined.Add,
                        contentDescription = null,
                        modifier = Modifier.size(Spacing.IconSmall),
                    )
                    Spacer(Modifier.width(Spacing.Small))
                    Text(stringResource(R.string.apps_install))
                }
            }
        }
        if (packages.isEmpty()) {
            SectionCard(title = stringResource(R.string.apps_empty)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Android,
                        contentDescription = null,
                        modifier = Modifier.size(Spacing.IconLarge),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.apps_empty_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        } else {
            SettingsSection(installedTitle) {
                packages.forEach { packageName ->
                    val facts = factsByPackage[packageName]
                    item(
                        title = facts?.label ?: packageName,
                        summary = when {
                            facts == null -> reading
                            facts.installed -> context.getString(
                                R.string.apps_package_version,
                                facts.packageName,
                                facts.version.orEmpty(),
                            )
                            else -> notInstalled
                        },
                        leading = { ManagedAppIcon(facts?.icon) },
                        trailing = {
                            if (busy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(Spacing.IconMedium),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                IconButton(
                                    onClick = { confirmUninstall = packageName },
                                    enabled = connected,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = stringResource(R.string.apps_uninstall),
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }
        snapshot.lastInstallMessage?.let { message ->
            PageHint(stringResource(R.string.apps_last_install, message))
        }
    }
    confirmUninstall?.let { packageName ->
        val facts = factsByPackage[packageName]
        val label = facts?.label ?: packageName
        ConfirmDialog(
            title = stringResource(R.string.apps_uninstall_title, label),
            text = stringResource(R.string.apps_uninstall_text, label, packageName),
            confirmLabel = stringResource(R.string.apps_uninstall_confirm),
            destructive = true,
            onConfirm = {
                confirmUninstall = null
                onUninstall(packageName)
            },
            onDismiss = { confirmUninstall = null },
        )
    }
}
