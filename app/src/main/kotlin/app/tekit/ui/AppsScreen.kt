package app.tekit.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tekit.primary.apps.OutsideApp
import app.tekit.primary.apps.ProfileApp
import app.tekit.primary.apps.ProfileApps
import app.tekit.primary.ProductRuntime
import app.tekit.primary.apps.outsideAppsOf
import app.tekit.primary.apps.systemAppsOf
import app.tekit.protocol.MdmApps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.tekit.R
import app.tekit.primary.apps.SystemApp
import app.tekit.state.AppConfig

@Composable
internal fun AppsScreen(
    snapshot: ProductRuntime.Snapshot,
    tab: AppsTab,
    catalogue: MdmApps?,
    systemLoading: Boolean,
    systemError: String?,
    systemBusy: Set<String>,
    appListUpdate: AppListUpdateState,
    busy: Boolean,
    onSelectTab: (AppsTab) -> Unit,
    onReloadSystemApps: () -> Unit,
    onUninstallOutside: (String) -> Unit,
    onDeleteOutsideRegistration: (String) -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onInstallSystemApp: (SystemApp) -> Unit,
    onUpdateSystemApp: (SystemApp) -> Unit,
    onUninstallSystemApp: (SystemApp) -> Unit,
    onOpenStatus: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        AppsTabRow(tab = tab, onSelect = onSelectTab)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                AppsTab.MINE -> ProfileAppsScreen()
                AppsTab.OUTSIDE -> OutsideAppsScreen(
                    snapshot = snapshot,
                    catalogue = catalogue,
                    loading = systemLoading,
                    error = systemError,
                    busy = busy || systemBusy.isNotEmpty(),
                    onReload = onReloadSystemApps,
                    onUninstall = onUninstallOutside,
                    onDeleteRegistration = onDeleteOutsideRegistration,
                    onUpdateConfig = onUpdateConfig,
                    onOpenStatus = onOpenStatus,
                )
                AppsTab.SYSTEM -> SystemAppsScreen(
                    connected = snapshot.daemonReady,
                    apps = remember(catalogue, snapshot.state) {
                        catalogue?.let { systemAppsOf(it, snapshot.state) }.orEmpty()
                    },
                    loading = systemLoading,
                    error = systemError,
                    busyPackages = systemBusy,
                    pageBusy = busy,
                    update = appListUpdate,
                    onReload = onReloadSystemApps,
                    onOpenStatus = onOpenStatus,
                    onInstall = onInstallSystemApp,
                    onUpdate = onUpdateSystemApp,
                    onUninstall = onUninstallSystemApp,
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
                selected = tab == AppsTab.OUTSIDE,
                onClick = { onSelect(AppsTab.OUTSIDE) },
                label = { Text(stringResource(R.string.apps_tab_outside)) },
            )
            FilterChip(
                selected = tab == AppsTab.SYSTEM,
                onClick = { onSelect(AppsTab.SYSTEM) },
                label = { Text(stringResource(R.string.apps_tab_system)) },
            )
        }
    }
}

@Composable
private fun ProfileAppsScreen() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var readback by remember { mutableStateOf<Result<List<ProfileApp>>?>(null) }
    var actionError by remember { mutableStateOf<Int?>(null) }
    var uninstallPackage by rememberSaveable { mutableStateOf<String?>(null) }
    var uninstallResult by rememberSaveable { mutableStateOf<Int?>(null) }
    var refresh by remember { mutableStateOf(0) }
    val uninstall = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        uninstallResult = result.resultCode
        readback = null
        refresh++
    }
    val request = refresh
    LaunchedEffect(lifecycle, request) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            readback = null
            val result: Result<List<ProfileApp>> = try {
                Result.success(withContext(Dispatchers.IO) { ProfileApps.list(context) })
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            if (refresh == request) readback = result
        }
    }
    val observedApps = readback
    val message = actionError ?: profileUninstallMessage(uninstallResult, uninstallPackage, observedApps)
    PageContent {
        Hint(stringResource(R.string.apps_inside_title))
        message?.let { Hint(stringResource(it)) }
        val error = observedApps?.exceptionOrNull()
        error?.let { failure ->
            val detail = failure.localizedMessage ?: failure.javaClass.simpleName
            Hint(stringResource(R.string.apps_inside_load_failed, detail))
            TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.apps_system_retry)) }
        }
        val current = observedApps?.getOrNull()
        when {
            current == null && error == null -> Hint(stringResource(R.string.apps_reading))
            current?.isEmpty() == true -> Hint(stringResource(R.string.apps_inside_empty))
            current != null -> SettingsSection(title = null) {
                current.forEach { app ->
                    SettingsItem(
                        title = app.label,
                        summary = stringResource(R.string.apps_package_version, app.packageName, app.version),
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                app.launch?.let { launch ->
                                    TextButton(onClick = {
                                        actionError = null
                                        try {
                                            context.startActivity(launch)
                                        } catch (_: ActivityNotFoundException) {
                                            actionError = R.string.apps_inside_open_failed
                                            refresh++
                                        } catch (_: SecurityException) {
                                            actionError = R.string.apps_inside_open_failed
                                        }
                                    }) { Text(stringResource(R.string.install_open_app)) }
                                }
                                IconButton(
                                    enabled = uninstallPackage == null || uninstallResult != null,
                                    onClick = {
                                        if (uninstallPackage != null && uninstallResult == null) return@IconButton
                                        uninstallPackage = app.packageName
                                        uninstallResult = null
                                        actionError = null
                                        try {
                                            uninstall.launch(ProfileApps.uninstallIntent(app.packageName))
                                        } catch (_: ActivityNotFoundException) {
                                            uninstallPackage = null
                                            actionError = R.string.apps_inside_uninstall_failed
                                        } catch (_: SecurityException) {
                                            uninstallPackage = null
                                            actionError = R.string.apps_inside_uninstall_failed
                                        }
                                    },
                                ) {
                                    Icon(TekitIcons.Delete, stringResource(R.string.apps_uninstall))
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

internal fun profileUninstallMessage(
    resultCode: Int?,
    packageName: String?,
    readback: Result<List<ProfileApp>>?,
): Int? = when (resultCode) {
    null -> null
    Activity.RESULT_CANCELED -> R.string.apps_inside_uninstall_cancelled
    Activity.RESULT_OK -> when {
        packageName == null || readback?.isFailure == true -> R.string.apps_inside_uninstall_unknown
        readback == null -> null
        readback.getOrThrow().any { it.packageName == packageName } -> R.string.apps_inside_uninstall_present
        else -> R.string.apps_inside_uninstall_done
    }
    else -> R.string.apps_inside_uninstall_failed
}

@Composable
private fun OutsideAppsScreen(
    snapshot: ProductRuntime.Snapshot,
    catalogue: MdmApps?,
    loading: Boolean,
    error: String?,
    busy: Boolean,
    onReload: () -> Unit,
    onUninstall: (String) -> Unit,
    onDeleteRegistration: (String) -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onOpenStatus: () -> Unit,
) {
    val packages = remember(catalogue, snapshot.state) { outsideAppsOf(catalogue, snapshot.state) }
    val alwaysRun = snapshot.state.config.alwaysRunApps
    var confirmUninstall by remember(catalogue) { mutableStateOf<OutsideApp?>(null) }
    var confirmDelete by remember(catalogue) { mutableStateOf<OutsideApp?>(null) }
    val enabled = snapshot.daemonReady && catalogue != null && !busy
    PageContent {
        DaemonNotice(snapshot.daemonReady, onOpenStatus)
        if (loading) Hint(stringResource(R.string.apps_reading))
        if (error != null) {
            Hint(stringResource(R.string.apps_outside_load_failed, error))
            TextButton(onClick = onReload) { Text(stringResource(R.string.apps_system_retry)) }
        }
        if (packages.isEmpty()) {
            Hint(stringResource(R.string.apps_outside_empty))
        } else {
            SettingsSection(title = null) {
                packages.forEach { app ->
                    OutsideAppRow(
                        app = app,
                        alwaysRun = app.packageName in alwaysRun,
                        enabled = enabled,
                        onAlwaysRun = { selected ->
                            onUpdateConfig { current ->
                                val others = current.alwaysRunApps - app.packageName
                                current.copy(alwaysRunApps = if (selected) others + app.packageName else others)
                            }
                        },
                        onUninstall = { confirmUninstall = app },
                        onDeleteRegistration = { confirmDelete = app },
                    )
                }
            }
            Hint(stringResource(R.string.apps_always_run_summary))
        }
    }
    confirmUninstall?.let { app ->
        ConfirmDialog(
            title = stringResource(R.string.apps_uninstall_title, app.label),
            text = stringResource(R.string.apps_uninstall_text, app.label, app.packageName),
            confirmLabel = stringResource(R.string.apps_uninstall),
            destructive = true,
            onConfirm = {
                confirmUninstall = null
                onUninstall(app.packageName)
            },
            onDismiss = { confirmUninstall = null },
        )
    }
    confirmDelete?.let { app ->
        ConfirmDialog(
            title = stringResource(R.string.apps_delete_registration_title, app.label),
            text = stringResource(R.string.apps_delete_registration_text, app.packageName),
            confirmLabel = stringResource(R.string.apps_delete_registration),
            destructive = true,
            onConfirm = {
                confirmDelete = null
                onDeleteRegistration(app.packageName)
            },
            onDismiss = { confirmDelete = null },
        )
    }
}

@Composable
private fun OutsideAppRow(
    app: OutsideApp,
    alwaysRun: Boolean,
    enabled: Boolean,
    onAlwaysRun: (Boolean) -> Unit,
    onUninstall: () -> Unit,
    onDeleteRegistration: () -> Unit,
) {
    val observed = app.catalogue
    val version = observed?.installedVersionCode
    val installation = when {
        observed != null && version != null -> stringResource(
            R.string.apps_system_version_value,
            observed.installedVersionName.orEmpty(),
            version,
        )
        observed != null -> stringResource(R.string.apps_not_installed)
        else -> stringResource(R.string.apps_outside_install_unknown)
    }
    val registration = stringResource(
        when (app.hasRegistration) {
            true -> R.string.apps_outside_registered
            false -> R.string.apps_outside_not_registered
            null -> R.string.apps_outside_registration_unknown
        },
    )
    SectionRow {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.XSmall)) {
            Text(app.label, style = MaterialTheme.typography.titleMedium)
            Hint(app.packageName)
            Hint(stringResource(R.string.apps_outside_status, installation, registration))
            if (app.installPending) Hint(stringResource(R.string.install_pending_title))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = alwaysRun,
                    onClick = { onAlwaysRun(!alwaysRun) },
                    enabled = enabled && (alwaysRun || version != null),
                    label = { Text(stringResource(R.string.apps_always_run)) },
                )
                TextButton(
                    onClick = onUninstall,
                    enabled = enabled && (version != null || app.trackedInstall),
                ) { Text(stringResource(R.string.apps_uninstall)) }
                TextButton(onClick = onDeleteRegistration, enabled = enabled && app.hasRegistration != false) {
                    Text(stringResource(R.string.apps_delete_registration))
                }
            }
        }
    }
}

/** The install action of the Apps top bar; it shows the running operation instead while [busy]. */
@Composable
internal fun InstallAction(label: Int, enabled: Boolean, busy: Boolean, onInstall: () -> Unit) {
    if (busy) {
        CircularProgressIndicator(Modifier.size(Spacing.Large), strokeWidth = 2.dp)
    } else {
        Button(onClick = onInstall, enabled = enabled) {
            ButtonIcon(TekitIcons.Add)
            Text(stringResource(label))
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
    Spacer(Modifier.width(Spacing.Medium))
}
