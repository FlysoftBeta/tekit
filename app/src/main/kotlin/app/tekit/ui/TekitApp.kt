package app.tekit.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.tekit.ipc.DaemonCommand
import app.tekit.currentUserId
import app.tekit.InstallActivity
import app.tekit.primary.apps.InstallPackages
import app.tekit.OutsideInstallActivity
import app.tekit.primary.PrimaryRuntime
import app.tekit.R
import app.tekit.primary.PrimaryVpnStartup
import app.tekit.primary.update.UpdatePackage
import app.tekit.companion.activation.engineerModeIntent
import app.tekit.protocol.describe
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Compose shell: the five destinations with their pages, under a bottom bar on narrow windows
 * and beside a rail on tablets. It reads the published product snapshot and owns only screen-local
 * state in [TekitUiState].
 */
@Composable
internal fun TekitApp(runtime: PrimaryRuntime) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val ui = remember(runtime, snackbarHostState) {
        TekitUiState(runtime, context, scope, snackbarHostState)
    }
    val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
    val companionOperation by runtime.companionSetup.operation.collectAsStateWithLifecycle()
    val vpn = runtime.vpn
    val vpnState by vpn.state.collectAsStateWithLifecycle()
    val kernelReload by vpn.kernelReload.collectAsStateWithLifecycle()
    val companionSession by runtime.companionSession.collectAsStateWithLifecycle()

    val config = snapshot.state.config
    val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator() }
    val openStatus: () -> Unit = { navigator.open(Route.Status) }
    val openNetwork: () -> Unit = { navigator.select(Destination.Network) }
    val logService = runtime.logs
    val logs by logService.state.collectAsStateWithLifecycle()

    DisposableEffect(ui) {
        onDispose { ui.display.cancelPendingOrOpenTrial() }
    }

    LaunchedEffect(ui, snapshot.daemonGeneration) {
        ui.onDaemonSessionChanged(snapshot.daemonGeneration)
    }

    // The package dialogs run the App's own browser; the system document picker does not work on the
    // target ROM. The target is cleared when the dialog closes or a file is picked.
    var filePickerTarget by remember { mutableStateOf<FilePickerTarget?>(null) }
    LaunchedEffect(companionOperation, filePickerTarget) {
        if (companionOperation != null && filePickerTarget == FilePickerTarget.Update) {
            filePickerTarget = null
        }
    }

    val (connectingCompanion, connectCompanion) = rememberCompanionConnection(snackbarHostState)
    val currentConnectCompanion by rememberUpdatedState(connectCompanion)
    LaunchedEffect(runtime, lifecycle, ui) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            runtime.companionSetup.automaticConnectionOffers.collect { generation ->
                connectAfterCompanionSetup(
                    canConnect = {
                        !ui.busy && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            runtime.companionSetup.canConnectAfterAutomaticSetup(generation)
                    },
                    readSharing = { withContext(Dispatchers.IO) { runtime.statusSharing.view() } },
                    connect = { currentConnectCompanion(it) },
                )
            }
        }
    }
    val installAndConnectCompanion: () -> Unit = {
        ui.maintenance.installAndConnectCompanion(lifecycle, connectCompanion)
    }

    // The manual path copies the direct-start command before opening the page; the confirmation is
    // a toast because the page covers the App's snackbar.
    val openEngineerMode: () -> Unit = manual@{
        val sourceDir = context.applicationInfo.sourceDir
        if (sourceDir.isNullOrBlank()) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.activation_apk_missing))
            }
            return@manual
        }
        val command = try {
            DaemonCommand.command(sourceDir, currentUserId())
        } catch (failure: RuntimeException) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    context.getString(R.string.activation_command_failed, failure.describe()),
                )
            }
            return@manual
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
            ClipData.newPlainText(context.getString(R.string.activation_manual), command),
        )
        try {
            context.startActivity(engineerModeIntent())
            Toast.makeText(context, R.string.activation_command_copied, Toast.LENGTH_LONG).show()
        } catch (failure: ActivityNotFoundException) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.engineer_mode_missing))
            }
        } catch (failure: SecurityException) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    context.getString(R.string.engineer_mode_failed, failure.describe()),
                )
            }
        }
    }

    val accessibilityConnected = companionSession?.accessibilityConnected
    val issue = statusIssue(snapshot, vpnState, accessibilityConnected)

    // The panel and the editor install their own handlers, which run before this one.
    BackHandler(enabled = navigator.canGoBack, onBack = navigator::back)

    val savedPages = rememberSaveableStateHolder()
    var openPages by remember { mutableStateOf(navigator.stack) }
    LaunchedEffect(navigator.stack) {
        (openPages - navigator.stack.toSet()).forEach { savedPages.removeState(it.key) }
        openPages = navigator.stack
    }

    @Composable
    fun DestinationPage(destination: Destination) {
        when (destination) {
            Destination.Overview -> PageFrame(
                title = destination.label,
                actions = {
                    IconButton(onClick = runtime::refresh) {
                        Icon(
                            imageVector = TekitIcons.Refresh,
                            contentDescription = stringResource(R.string.action_refresh),
                        )
                    }
                },
            ) {
                OverviewScreen(
                    snapshot = snapshot,
                    issue = issue,
                    vpnState = vpnState,
                    onRetryVpn = PrimaryVpnStartup::onVpnIntentChanged,
                    onOpenNetwork = openNetwork,
                    onRepair = ui::repairPermissions,
                    onOpenStatus = openStatus,
                )
            }
            Destination.Apps -> PageFrame(
                title = destination.label,
                actions = {
                    when (ui.apps.tab) {
                        AppsTab.MINE -> InstallAction(
                            label = R.string.action_install_package,
                            enabled = true,
                            busy = false,
                            onInstall = { filePickerTarget = FilePickerTarget.Install },
                        )
                        AppsTab.OUTSIDE -> InstallAction(
                            label = R.string.apps_outside_choose_package,
                            enabled = snapshot.daemonReady && ui.apps.busySystemPackages.isEmpty(),
                            busy = ui.busy,
                            onInstall = { filePickerTarget = FilePickerTarget.OutsideInstall },
                        )
                        AppsTab.SYSTEM -> UpdateAppListAction(
                            enabled = snapshot.daemonReady &&
                                !ui.busy &&
                                ui.apps.busySystemPackages.isEmpty() &&
                                ui.appListReview.status !is AppListUpdateState.Review,
                            update = ui.appListReview.status,
                            onStart = ui.appListReview::start,
                        )
                    }
                },
            ) {
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    if (ui.apps.tab != AppsTab.MINE) ui.apps.loadCatalogue()
                }
                AppsScreen(
                    snapshot = snapshot,
                    apps = ui.apps,
                    appListUpdate = ui.appListReview.status,
                    onUpdateConfig = ui::updateConfig,
                    onOpenStatus = openStatus,
                )
            }
            Destination.Network -> PageFrame(title = destination.label) {
                NetworkScreen(
                    config = config,
                    vpnEnabled = snapshot.state.vpnWanted,
                    vpnState = vpnState,
                    kernelReload = kernelReload,
                    statusSharing = runtime.statusSharing,
                    companionConnected = companionSession != null,
                    companionInstalled = snapshot.state.companionInstalled,
                    companionOperation = companionOperation,
                    daemonReady = snapshot.daemonReady,
                    settingsBusy = ui.busy,
                    onSetupCompanion = installAndConnectCompanion,
                    onRetryVpn = PrimaryVpnStartup::onVpnIntentChanged,
                    onOpenAdvanced = { navigator.open(Route.NetworkAdvanced) },
                    connectingCompanion = connectingCompanion,
                    onConnectCompanion = { sharing ->
                        if (!ui.busy && runtime.companionSetup.operation.value == null) connectCompanion(sharing)
                    },
                    onReload = vpn::reload,
                    onOpenPanel = { navigator.open(Route.Proxy) },
                    onEditConfig = { navigator.open(Route.Config) },
                    onOpenLocalPolicy = { navigator.open(Route.LocalPolicy) },
                    onFindProcessChange = ui::setFindProcess,
                )
            }
            Destination.Device -> PageFrame(title = destination.label) {
                DeviceScreen(
                    config = config,
                    connected = snapshot.daemonReady,
                    busy = ui.busy,
                    dockOpenMode = snapshot.state.dockOpenMode,
                    companionInstalled = snapshot.state.companionInstalled,
                    companionBusy = companionOperation != null,
                    onDockOpenModeChange = ui::setDockOpenMode,
                    onOpenOverlaySettings = ui::openDockOverlaySettings,
                    densityPercent = ui.display.densityPercent,
                    densityUnavailable = ui.display.densityUnavailable,
                    onDensityAdjust = ui.display::adjustDensity,
                    onDensityApply = ui.display::applyDensity,
                    onUpdateConfig = ui::updateConfig,
                    onLocalAdmin = { ui.startLocalAdmin(vpnState is VpnState.Running) },
                    onOpenStatus = openStatus,
                )
            }
            Destination.Maintenance -> PageFrame(title = destination.label) {
                MaintenanceScreen(
                    snapshot = snapshot,
                    issue = issue,
                    logs = logs,
                    busy = ui.busy,
                    companionOperation = companionOperation,
                    connectingCompanion = connectingCompanion,
                    onOpenStatus = openStatus,
                    onOpenLogs = { navigator.open(Route.Logs) },
                    onPickUpdate = { filePickerTarget = FilePickerTarget.Update },
                    onRemoveCompanion = ui.maintenance::removeCompanion,
                    onSetupCompanion = installAndConnectCompanion,
                    onDeleteManagedProfile = ui.maintenance::deleteManagedProfile,
                )
            }
        }
    }

    @Composable
    fun RoutePage(route: Route) {
        val back = navigator::back
        when (route) {
            Route.Status -> PageFrame(title = R.string.status_title, onBack = back) {
                StatusScreen(
                    snapshot = snapshot,
                    busy = ui.busy,
                    vpnState = vpnState,
                    accessibilityConnected = accessibilityConnected,
                    onOpenEngineerMode = openEngineerMode,
                    onOpenNetwork = openNetwork,
                    onRepair = ui::repairPermissions,
                    onStopDaemon = ui::stopDaemon,
                    onUpdateConfig = ui::updateConfig,
                )
            }
            Route.LocalPolicy -> PageFrame(title = R.string.local_policy_title, onBack = back) {
                LocalPolicyScreen(config = config, onUpdateConfig = ui::updateConfig)
            }
            Route.NetworkAdvanced -> PageFrame(title = R.string.network_advanced_title, onBack = back) {
                NetworkAdvancedScreen(vpnEnabled = snapshot.state.vpnWanted, onVpnEnabledChange = vpn::setWanted)
            }
            Route.Logs -> LogsScreen(
                config = config.logCollect,
                logs = logs,
                savedFilter = snapshot.state.logFilter,
                onBack = back,
                onFilterChange = ui::setLogFilter,
                onCaptureNow = ui::captureLogNow,
                onOpenSettings = { navigator.open(Route.LogSettings) },
                onOpenExternal = ui::openLogExternally,
                loadView = logService::logView,
                lines = logService::logLines,
            )
            Route.LogSettings -> PageFrame(title = R.string.log_settings_title, onBack = back) {
                LogSettingsScreen(
                    config = config.logCollect,
                    collecting = logs.collecting,
                    onUpdateConfig = ui::updateConfig,
                    onClear = ui::clearLogs,
                )
            }
            Route.Proxy -> ProxyScreen(
                vpnState = vpnState,
                kernelReload = kernelReload,
                onDismissReload = vpn::dismissKernelReload,
                onBack = back,
            )
            Route.Config -> ConfigEditorScreen(onBack = back)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val rail = maxWidth >= RailMinWidth
        val route = navigator.route
        val showNavigation = route?.fullScreen != true
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!rail && showNavigation) DestinationBar(navigator)
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding(),
            ) {
                if (rail && showNavigation) DestinationRail(navigator)
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    savedPages.SaveableStateProvider(route?.key ?: navigator.destination.name) {
                        if (route == null) {
                            DestinationPage(navigator.destination)
                        } else {
                            RoutePage(route)
                        }
                    }
                }
            }
        }
    }

    filePickerTarget?.let { target ->
        FilePickerDialog(
            title = stringResource(
                when (target) {
                    FilePickerTarget.Install -> R.string.action_install_package
                    FilePickerTarget.OutsideInstall -> R.string.apps_outside_choose_package
                    FilePickerTarget.Update -> R.string.maintenance_update_pick
                },
            ),
            accept = when (target) {
                FilePickerTarget.Install, FilePickerTarget.OutsideInstall -> InstallPackages::isPackageFile
                FilePickerTarget.Update -> UpdatePackage::isPackageFile
            },
            onDismiss = { filePickerTarget = null },
            onPick = { file ->
                filePickerTarget = null
                when (target) {
                    FilePickerTarget.Install -> context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.fromFile(file), context, InstallActivity::class.java),
                    )
                    FilePickerTarget.OutsideInstall -> context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.fromFile(file), context, OutsideInstallActivity::class.java),
                    )
                    FilePickerTarget.Update -> ui.maintenance.updatePackage(file)
                }
            },
        )
    }
    ui.maintenance.volumeRequest?.let { request ->
        // Each volume gets a fresh picker in the previously selected file's folder.
        key(request) {
            FilePickerDialog(
                title = stringResource(R.string.update_volume_pick, request.number),
                accept = UpdatePackage::isPackageFile,
                onDismiss = request::dismiss,
                onPick = request::select,
                initialDirectory = request.directory,
            )
        }
    }
    ui.display.trial?.let { trial ->
        DensityTrialDialog(
            trial = trial,
            onConfirm = { ui.display.confirmTrial(trial) },
            onCancel = { ui.display.cancelTrial(trial) },
        )
    }
    val review = ui.appListReview.status as? AppListUpdateState.Review
    if (review != null && review.request.generation == snapshot.daemonGeneration) {
        key(review.request) {
            AppListReviewDialog(
                plan = review.plan,
                blocklist = snapshot.state.appListBlocklist,
                blocklistError = review.blocklistError,
                onSaveBlocklist = { ui.appListReview.saveBlocklist(review.request, it) },
                onApply = { ui.appListReview.apply(review.request, it) },
                onDismiss = { ui.appListReview.dismiss(review.request) },
            )
        }
    }
    ui.maintenance.removalFailure?.let { failure ->
        AlertDialog(
            onDismissRequest = ui.maintenance::dismissRemovalFailure,
            title = { Text(failure.title) },
            text = { Text(failure.dialogText()) },
            confirmButton = {
                TextButton(onClick = ui.maintenance::dismissRemovalFailure) {
                    Text(stringResource(R.string.got_it))
                }
            },
        )
    }
}

private val Destination.label: Int
    @StringRes get() = when (this) {
        Destination.Overview -> R.string.tab_overview
        Destination.Apps -> R.string.tab_apps
        Destination.Network -> R.string.tab_network
        Destination.Device -> R.string.tab_device
        Destination.Maintenance -> R.string.tab_maintenance
    }

private val Destination.icon: ImageVector
    get() = when (this) {
        Destination.Overview -> TekitIcons.Overview
        Destination.Apps -> TekitIcons.Apps
        Destination.Network -> TekitIcons.Network
        Destination.Device -> TekitIcons.Device
        Destination.Maintenance -> TekitIcons.Maintenance
    }

@Composable
private fun DestinationBar(navigator: Navigator) {
    NavigationBar {
        Destination.entries.forEach { destination ->
            NavigationBarItem(
                selected = destination == navigator.destination,
                onClick = { navigator.select(destination) },
                icon = { Icon(destination.icon, contentDescription = null) },
                label = { Text(stringResource(destination.label)) },
            )
        }
    }
}

@Composable
private fun DestinationRail(navigator: Navigator) {
    NavigationRail {
        Spacer(Modifier.weight(1f))
        Destination.entries.forEach { destination ->
            NavigationRailItem(
                selected = destination == navigator.destination,
                onClick = { navigator.select(destination) },
                icon = { Icon(destination.icon, contentDescription = null) },
                label = { Text(stringResource(destination.label)) },
            )
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun DensityTrialDialog(
    trial: DensityTrial,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    var seconds by remember(trial) { mutableStateOf(TRIAL_SECONDS) }
    LaunchedEffect(trial) {
        while (seconds > 0) {
            delay(1_000L)
            seconds -= 1
        }
        onCancel()
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.density_trial_title, TRIAL_SECONDS)) },
        text = {
            Text(
                stringResource(
                    R.string.density_trial_text,
                    trial.applied.targetDensity,
                    trial.percent,
                    seconds,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.density_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** Which operation the file picker is collecting a file for. */
private enum class FilePickerTarget {
    Install,
    OutsideInstall,
    Update,
}

private const val TRIAL_SECONDS = 10
