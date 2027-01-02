package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.TekitApplication
import app.tekit.maintenance.AppListUpdateState
import app.tekit.catalog.SystemApp
import app.tekit.state.AppConfig

/**
 * The Apps page. A fixed chip row picks between the managed apps and the OEM application
 * catalogue; the managed list keeps the page scroll container, the catalogue uses its own list.
 */
@Composable
internal fun AppsScreen(
    snapshot: ProductRuntime.Snapshot,
    tab: AppsTab,
    systemApps: List<SystemApp>,
    systemLoading: Boolean,
    systemError: String?,
    systemBusy: Set<String>,
    appListUpdate: AppListUpdateState,
    blocklistError: String?,
    managedPackageMessage: String?,
    busy: Boolean,
    onSelectTab: (AppsTab) -> Unit,
    onReloadSystemApps: () -> Unit,
    onUninstall: (String) -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onInstallSystemApp: (SystemApp) -> Unit,
    onUpdateSystemApp: (SystemApp) -> Unit,
    onUninstallSystemApp: (SystemApp) -> Unit,
    onBlockSystemApp: (String) -> Unit,
    onOpenStatus: () -> Unit,
) {
    val blockedPackages = snapshot.state.blockedSystemApps
    val visibleSystemApps = remember(systemApps, blockedPackages) {
        val blocked = blockedPackages.toHashSet()
        systemApps.filterNot { it.row.packageName in blocked }
    }
    Column(Modifier.fillMaxSize()) {
        AppsTabRow(tab = tab, onSelect = onSelectTab)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                AppsTab.MINE -> MineApps(
                    snapshot = snapshot,
                    managedPackageMessage = managedPackageMessage,
                    busy = busy,
                    onUninstall = onUninstall,
                    onUpdateConfig = onUpdateConfig,
                    onOpenStatus = onOpenStatus,
                )
                AppsTab.SYSTEM -> SystemAppsScreen(
                    connected = snapshot.daemonConnected,
                    apps = visibleSystemApps,
                    loading = systemLoading,
                    error = systemError,
                    busyPackages = systemBusy,
                    pageBusy = busy,
                    update = appListUpdate,
                    blocklistError = blocklistError,
                    onReload = onReloadSystemApps,
                    onOpenStatus = onOpenStatus,
                    onInstall = onInstallSystemApp,
                    onUpdate = onUpdateSystemApp,
                    onUninstall = onUninstallSystemApp,
                    onBlock = onBlockSystemApp,
                )
            }
        }
    }
}

@Composable
private fun AppsTabRow(tab: AppsTab, onSelect: (AppsTab) -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Row(
            modifier = Modifier
                .widthIn(max = PageMaxWidth)
                .fillMaxWidth()
                .padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
            horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            FilterChip(
                selected = tab == AppsTab.MINE,
                onClick = { onSelect(AppsTab.MINE) },
                label = { Text(stringResource(R.string.apps_tab_mine)) },
            )
            FilterChip(
                selected = tab == AppsTab.SYSTEM,
                onClick = { onSelect(AppsTab.SYSTEM) },
                label = { Text(stringResource(R.string.apps_tab_system)) },
            )
        }
    }
}

/** The managed apps; each row holds the keep-running choice and the uninstall action. */
@Composable
private fun MineApps(
    snapshot: ProductRuntime.Snapshot,
    managedPackageMessage: String?,
    busy: Boolean,
    onUninstall: (String) -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onOpenStatus: () -> Unit,
) {
    val packages = snapshot.state.managedApps
    val context = LocalContext.current
    val focus = (context.applicationContext as TekitApplication).focus
    val focusRecord by focus.records.collectAsStateWithLifecycle()
    val alwaysRun = snapshot.state.config.alwaysRunApps
    val factsByPackage = rememberInstalledAppFacts(packages, managedPackageMessage)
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
                        focusSelected = (packageName in focusRecord.selected).takeIf {
                            factsByPackage[packageName]?.installed == true
                        },
                        onFocusSelect = { selected -> focus.select(packageName, selected) },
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
            Hint(
                text = stringResource(R.string.focus_app_setting_summary),
                modifier = Modifier.padding(horizontal = Spacing.XSmall),
            )
        }
        managedPackageMessage?.let { message ->
            SelectionContainer {
                Hint(
                    text = stringResource(R.string.apps_last_install, message),
                    modifier = Modifier.padding(horizontal = Spacing.XSmall),
                )
            }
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
            Text(stringResource(R.string.action_install_package))
        }
    }
    Spacer(Modifier.width(Spacing.Medium))
}

/** The "更新应用列表" action of the system tab; planning and applying show a progress instead. */
@Composable
internal fun UpdateAppListAction(
    enabled: Boolean,
    update: AppListUpdateState,
    onStart: () -> Unit,
) {
    if (update == AppListUpdateState.Planning || update == AppListUpdateState.Applying) {
        CircularProgressIndicator(Modifier.size(Spacing.Large), strokeWidth = 2.dp)
    } else {
        Button(onClick = onStart, enabled = enabled) {
            ButtonIcon(TekitIcons.Refresh)
            Text(stringResource(R.string.apps_update_list_action))
        }
    }
}

@Composable
private fun ManagedAppRow(
    packageName: String,
    facts: InstalledAppFacts?,
    alwaysRun: Boolean,
    busy: Boolean,
    connected: Boolean,
    focusSelected: Boolean?,
    onFocusSelect: (Boolean) -> Unit,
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
                if (focusSelected != null) {
                    Spacer(Modifier.width(Spacing.XSmall))
                    FilterChip(
                        selected = focusSelected,
                        onClick = { onFocusSelect(!focusSelected) },
                        label = { Text(stringResource(R.string.focus_app_setting)) },
                        leadingIcon = if (focusSelected) {
                            { Icon(TekitIcons.Check, null, Modifier.size(Spacing.IconSmall)) }
                        } else null,
                    )
                }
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
