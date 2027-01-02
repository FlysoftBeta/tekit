package app.tekit.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.tekit.ActivationController
import app.tekit.BuildConfig
import app.tekit.DaemonRegistry
import app.tekit.InstallActivity
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.TekitApplication
import app.tekit.bridge.SprdStartupSettings
import app.tekit.focus.FocusDashboard
import app.tekit.install.InstallPackages
import app.tekit.maintenance.AppListUpdateState
import app.tekit.protocol.SprdStartupStatus
import app.tekit.runtime.DensityTrial
import app.tekit.update.SelfUpdateOperation
import app.tekit.update.UpdatePackage
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The Compose shell: the destinations and their pages, under a bottom bar on narrow windows
 * and beside a rail on tablets. It reads the published product snapshot and owns only screen-local
 * state in [TekitUiState].
 */
@Composable
internal fun TekitApp(runtime: ProductRuntime) {
    val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val ui = remember(runtime, snackbarHostState) {
        TekitUiState(runtime, context, scope, snackbarHostState)
    }
    val packages = runtime.packageMaintenance
    val maintenance by packages.state.collectAsStateWithLifecycle()
    val display = runtime.displayOperations
    val displayState by display.state.collectAsStateWithLifecycle()
    val manualUninstall by runtime.manualUninstall.state.collectAsStateWithLifecycle()
    var showUninstall by rememberSaveable { mutableStateOf(false) }
    var showSystemAppBlocklist by rememberSaveable { mutableStateOf(false) }
    val notice by runtime.operationMessage.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        notice?.let {
            snackbarHostState.showSnackbar(it.text)
            runtime.acknowledgeOperationMessage(it)
        }
    }
    val selfUpdate by runtime.selfUpdates.state.collectAsStateWithLifecycle()
    val updateMessage by runtime.selfUpdates.message.collectAsStateWithLifecycle()
    val managedPackageMessage by runtime.installOperations.message.collectAsStateWithLifecycle()
    val operationBusy = maintenance.busy || displayState.busy || selfUpdate.isRunning
    val pageBusy = operationBusy || manualUninstall.active
    val finishedUpdate = selfUpdate as? SelfUpdateOperation.Finished
    LaunchedEffect(finishedUpdate) {
        if (finishedUpdate != null) {
            snackbarHostState.showSnackbar(updateOperationMessage(context, finishedUpdate.result))
            runtime.selfUpdates.acknowledge(finishedUpdate)
        }
    }
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val kernelReload by VpnController.kernelReload.collectAsStateWithLifecycle()

    val config = snapshot.state.config
    val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator() }
    val guidePreferences = remember(context) {
        context.getSharedPreferences("guide", Context.MODE_PRIVATE)
    }
    LifecycleResumeEffect(navigator, guidePreferences) {
        if (guidePreferences.getInt("shown_version_code", 0) < BuildConfig.VERSION_CODE) {
            navigator.select(Destination.Overview)
            navigator.open(Route.Guide)
            guidePreferences.edit().putInt("shown_version_code", BuildConfig.VERSION_CODE).apply()
        }
        onPauseOrDispose {}
    }
    val openStatus: () -> Unit = { navigator.open(Route.Status) }
    val logs by runtime.logs.state.collectAsStateWithLifecycle()

    var activationMessage by remember { mutableStateOf(ActivationController.message()) }
    var activationRunning by remember { mutableStateOf(ActivationController.isRunning()) }
    var accessibilityConnected by remember {
        mutableStateOf(ActivationController.isAccessibilityConnected())
    }

    val activationListener = remember(activity) {
        ActivationController.Listener {
            val message = ActivationController.message()
            val running = ActivationController.isRunning()
            val update = {
                activationMessage = message
                activationRunning = running
            }
            if (activity != null) activity.runOnUiThread { update() } else update()
        }
    }
    DisposableEffect(activationListener) {
        ActivationController.addListener(activationListener)
        onDispose { ActivationController.removeListener(activationListener) }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var sprdStartup by remember(runtime) { mutableStateOf<SprdStartupStatus?>(null) }
    LaunchedEffect(runtime, lifecycleOwner, snapshot.daemonConnected, snapshot.daemonStatus?.pid) {
        sprdStartup = null
        if (SprdStartupSettings.supported && snapshot.daemonConnected) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    sprdStartup = runtime.readSprdStartup()
                    delay(SPRD_STARTUP_REFRESH_MS)
                }
            }
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessibilityConnected = ActivationController.isAccessibilityConnected()
                activationMessage = ActivationController.message()
                activationRunning = ActivationController.isRunning()
                ActivationController.autoActivate()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(snapshot.daemonConnected, maintenance.catalogueRevision) {
        ui.loadSystemApps()
    }

    // The package dialogs run the App's own browser; the system document picker does not work on the
    // target ROM. The target is cleared when the dialog closes or a file is picked.
    var filePickerTarget by remember { mutableStateOf<FilePickerTarget?>(null) }

    val vpnPermissionDenied = stringResource(R.string.vpn_permission_denied)
    val vpnConsentUnavailable = stringResource(R.string.vpn_consent_unavailable)
    val accessibilitySettingsUnavailable = stringResource(R.string.accessibility_settings_unavailable)
    val vpnConsent = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            runtime.startVpn()
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(vpnPermissionDenied)
            }
        }
    }

    val startVpn: () -> Unit = {
        if (vpnState !is VpnState.Starting && vpnState !is VpnState.Running) {
            val consent = VpnController.consentIntent(context)
            if (consent == null) {
                runtime.startVpn()
            } else {
                try {
                    vpnConsent.launch(consent)
                } catch (failure: ActivityNotFoundException) {
                    scope.launch {
                        snackbarHostState.showSnackbar(vpnConsentUnavailable)
                    }
                }
            }
        }
    }
    val openAccessibilitySettings: () -> Unit = {
        try {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (failure: ActivityNotFoundException) {
            scope.launch {
                snackbarHostState.showSnackbar(accessibilitySettingsUnavailable)
            }
        }
    }
    val activate: () -> Unit = {
        if (DaemonRegistry.isConnected()) {
            runtime.retryHandshake()
        } else {
            activity?.let { ActivationController.activate(it) }
        }
    }

    val activation = ActivationUi(activationMessage, activationRunning, accessibilityConnected)
    val issue = statusIssue(snapshot, vpnState, accessibilityConnected, sprdStartup)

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
                    IconButton(onClick = ui::refresh) {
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
                    activation = activation,
                    onActivate = activate,
                    onRepair = ui::repairPermissions,
                    onOpenAccessibility = openAccessibilitySettings,
                    onOpenStatus = openStatus,
                    onOpenGuide = { navigator.open(Route.Guide) },
                )
            }
            Destination.Apps -> PageFrame(
                title = destination.label,
                actions = {
                    when (ui.appsTab) {
                        AppsTab.MINE -> InstallAction(
                            enabled = snapshot.daemonConnected,
                            busy = pageBusy,
                            onInstall = { filePickerTarget = FilePickerTarget.Install },
                        )
                        AppsTab.SYSTEM -> {
                            UpdateAppListAction(
                                enabled = snapshot.daemonConnected && !pageBusy && !maintenance.appListUpdate.active,
                                update = maintenance.appListUpdate,
                                onStart = packages::startAppListUpdate,
                            )
                            TextButton(
                                onClick = { showSystemAppBlocklist = true },
                                enabled = !maintenance.appListUpdate.active,
                            ) {
                                ButtonIcon(TekitIcons.Block)
                                Text(stringResource(R.string.apps_system_blocklist_title))
                            }
                        }
                    }
                },
            ) {
                AppsScreen(
                    snapshot = snapshot,
                    managedPackageMessage = managedPackageMessage,
                    tab = ui.appsTab,
                    systemApps = ui.systemApps,
                    systemLoading = ui.systemLoading,
                    systemError = ui.systemError,
                    systemBusy = maintenance.systemBusy,
                    appListUpdate = maintenance.appListUpdate,
                    blocklistError = maintenance.blocklistError,
                    busy = pageBusy,
                    onSelectTab = ui::selectAppsTab,
                    onReloadSystemApps = ui::loadSystemApps,
                    onUninstall = packages::uninstall,
                    onUpdateConfig = runtime::submitConfigChange,
                    onInstallSystemApp = { packages.installSystemApp(it) },
                    onUpdateSystemApp = { packages.installSystemApp(it, update = true) },
                    onUninstallSystemApp = packages::uninstallSystemApp,
                    onBlockSystemApp = packages::blockSystemApp,
                    onOpenStatus = openStatus,
                )
            }
            Destination.Wellbeing -> PageFrame(title = destination.label) {
                val app = context.applicationContext as TekitApplication
                FocusDashboard(app.focus, app.focusSites)
            }
            Destination.Network -> PageFrame(title = destination.label) {
                NetworkScreen(
                    config = config,
                    vpnState = vpnState,
                    kernelReload = kernelReload,
                    onReload = ui::reloadVpn,
                    onOpenPanel = { navigator.open(Route.Proxy) },
                    onEditConfig = { navigator.open(Route.Config) },
                    onOpenLocalPolicy = { navigator.open(Route.LocalPolicy) },
                    onFindProcessChange = runtime::setFindProcess,
                    onUpdateConfig = runtime::submitConfigChange,
                )
            }
            Destination.Device -> PageFrame(title = destination.label) {
                DeviceScreen(
                    config = config,
                    connected = snapshot.daemonConnected,
                    busy = pageBusy,
                    densityPercent = displayState.percent,
                    densityUnavailable = displayState.unavailable,
                    onDensityAdjust = display::adjust,
                    onDensityApply = display::startTrial,
                    onUpdateConfig = runtime::submitConfigChange,
                    onLocalAdmin = { ui.startLocalAdmin(vpnState is VpnState.Running) },
                    onOpenStatus = openStatus,
                )
            }
            Destination.Maintenance -> PageFrame(title = destination.label) {
                MaintenanceScreen(
                    snapshot = snapshot,
                    issue = issue,
                    logs = logs,
                    updateMessage = updateMessage,
                    busy = pageBusy,
                    activationRunning = activation.running,
                    onOpenStatus = openStatus,
                    onOpenLogs = { navigator.open(Route.Logs) },
                    onPickUpdate = { filePickerTarget = FilePickerTarget.Update },
                    onDehydrate = runtime::dehydrate,
                    onOpenUninstall = { showUninstall = true },
                    onUpdateConfig = runtime::submitConfigChange,
                )
            }
        }
    }

    @Composable
    fun RoutePage(route: Route) {
        val back = navigator::back
        when (route) {
            Route.Guide -> PageFrame(title = R.string.guide_title, onBack = back) {
                GuideScreen()
            }
            Route.Status -> PageFrame(title = R.string.status_title, onBack = back) {
                StatusScreen(
                    snapshot = snapshot,
                    busy = pageBusy,
                    vpnState = vpnState,
                    activation = activation,
                    onActivate = activate,
                    onOpenAccessibility = openAccessibilitySettings,
                    onStartVpn = startVpn,
                    onRepair = ui::repairPermissions,
                    onUpdateConfig = runtime::submitConfigChange,
                    onStopApp = { Process.killProcess(Process.myPid()) },
                    onStopDaemon = packages::stopDaemon,
                    sprdStartup = sprdStartup,
                    onOpenBatterySettings = ui::openSprdBatterySettings,
                )
            }
            Route.LocalPolicy -> PageFrame(title = R.string.local_policy_title, onBack = back) {
                LocalPolicyScreen(config = config, onUpdateConfig = runtime::submitConfigChange)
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
                loadView = ui::logView,
                lines = ui::logLines,
            )
            Route.LogSettings -> PageFrame(title = R.string.log_settings_title, onBack = back) {
                LogSettingsScreen(
                    config = config.logCollect,
                    collecting = logs.collecting,
                    onUpdateConfig = runtime::submitConfigChange,
                    onClear = ui::clearLogs,
                )
            }
            Route.Proxy -> ProxyScreen(onBack = back)
            Route.Config -> ConfigEditorScreen(runtime.configOperations, onBack = back)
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
                    FilePickerTarget.Update -> R.string.maintenance_update_pick
                },
            ),
            accept = when (target) {
                FilePickerTarget.Install -> InstallPackages::isPackageFile
                FilePickerTarget.Update -> UpdatePackage::isPackageFile
            },
            onDismiss = { filePickerTarget = null },
            onPick = { file ->
                filePickerTarget = null
                when (target) {
                    FilePickerTarget.Install -> context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.fromFile(file), context, InstallActivity::class.java),
                    )
                    FilePickerTarget.Update -> runtime.selfUpdates.start(file)
                }
            },
        )
    }
    (selfUpdate as? SelfUpdateOperation.WaitingForVolume)?.let { request ->
        // Keyed by volume so each request opens a fresh picker in the first file's folder.
        key(request) {
            FilePickerDialog(
                title = stringResource(R.string.update_volume_pick, request.number),
                accept = UpdatePackage::isPackageFile,
                onDismiss = { runtime.selfUpdates.answer(request, null) },
                onPick = { runtime.selfUpdates.answer(request, it) },
                initialDirectory = request.directory,
            )
        }
    }
    displayState.trial?.let { trial ->
        DensityTrialDialog(
            trial = trial,
            onConfirm = { display.finish(trial, confirm = true) },
            onCancel = { display.finish(trial, confirm = false) },
        )
    }
    if (showSystemAppBlocklist) {
        SystemAppBlocklistDialog(
            packages = snapshot.state.blockedSystemApps,
            enabled = snapshot.daemonConnected && !pageBusy && !maintenance.appListUpdate.active,
            error = maintenance.blocklistError,
            onBlock = packages::blockSystemApp,
            onUnblock = packages::unblockSystemApp,
            onDismiss = { showSystemAppBlocklist = false },
        )
    }
    (maintenance.appListUpdate as? AppListUpdateState.Review)?.let { review ->
        AppListReviewDialog(
            plan = review.plan,
            onApply = { packages.applyAppList(review.plan, it) },
            onDismiss = { packages.dismissAppListUpdate(review.plan) },
        )
    }
    if (showUninstall || manualUninstall.active || manualUninstall.finished) {
        UninstallDialog(
            snapshot = snapshot,
            busy = operationBusy,
            manual = manualUninstall,
            controller = runtime.manualUninstall,
            onTeardown = packages::teardown,
            onDismiss = { showUninstall = false },
        )
    }
    maintenance.teardownFailures?.let { result ->
        AlertDialog(
            onDismissRequest = packages::dismissTeardownFailures,
            title = { Text(stringResource(R.string.teardown_failed_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.teardown_failed_text,
                        teardownFailuresText(context, result),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = packages::dismissTeardownFailures) {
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
        Destination.Wellbeing -> R.string.focus_title
        Destination.Network -> R.string.tab_network
        Destination.Device -> R.string.tab_device
        Destination.Maintenance -> R.string.tab_maintenance
    }

private val Destination.icon: ImageVector
    get() = when (this) {
        Destination.Overview -> TekitIcons.Overview
        Destination.Apps -> TekitIcons.Apps
        Destination.Wellbeing -> TekitIcons.Wellbeing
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
    fun remainingSeconds(): Int =
        ((trial.expiresAt - SystemClock.elapsedRealtime() + 999L) / 1_000L).coerceAtLeast(0L).toInt()
    var seconds by remember(trial) { mutableStateOf(remainingSeconds()) }
    LaunchedEffect(trial) {
        while (seconds > 0) {
            delay(200L)
            seconds = remainingSeconds()
        }
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.density_trial_title, TRIAL_SECONDS)) },
        text = {
            Text(
                stringResource(
                    R.string.density_trial_text,
                    trial.targetDensity,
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

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

/** Which operation the file picker is collecting a file for. */
private enum class FilePickerTarget {
    Install,
    Update,
}

private const val TRIAL_SECONDS = (DensityTrial.TIMEOUT_MS / 1_000L).toInt()
private const val SPRD_STARTUP_REFRESH_MS = 10_000L
