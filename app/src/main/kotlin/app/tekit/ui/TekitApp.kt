package app.tekit.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ActivationController
import app.tekit.DaemonCommand
import app.tekit.DaemonRegistry
import app.tekit.InstallActivity
import app.tekit.InstallPackages
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.UpdatePackage
import app.tekit.engineerModeIntent
import app.tekit.protocol.describe
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.writeActivationScript
import java.io.IOException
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
internal fun TekitApp(runtime: ProductRuntime) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val ui = remember(runtime, snackbarHostState) {
        TekitUiState(runtime, context, scope, snackbarHostState)
    }
    val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val kernelReload by VpnController.kernelReload.collectAsStateWithLifecycle()

    val config = snapshot.state.config
    val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator() }
    val openStatus: () -> Unit = { navigator.open(Route.Status) }
    val logs by runtime.logs.collectAsStateWithLifecycle()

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

    // Resume is the only trigger of the automatic path: no background activation loop exists.
    val latestSnapshot = rememberUpdatedState(snapshot)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessibilityConnected = ActivationController.isAccessibilityConnected()
                activationMessage = ActivationController.message()
                activationRunning = ActivationController.isRunning()
                val current = latestSnapshot.value
                if (activity != null &&
                    current.state.config.autoActivation &&
                    !current.daemonConnected &&
                    ActivationController.isAccessibilityConnected()
                ) {
                    ActivationController.autoActivate(activity)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val openTrial = rememberUpdatedState(ui.trial)
    DisposableEffect(Unit) {
        onDispose {
            if (openTrial.value != null) ui.cancelTrialOnExit()
        }
    }

    LaunchedEffect(snapshot.daemonConnected) {
        ui.onDaemonConnectionChanged(snapshot.daemonConnected)
    }
    LaunchedEffect(snapshot.displayRecovery) {
        snapshot.displayRecovery?.let { ui.onDisplayRecovered(it.density) }
    }

    // The package dialogs run the App's own browser; the system document picker does not work on the
    // target ROM. The target is cleared when the dialog closes or a file is picked.
    var filePickerTarget by remember { mutableStateOf<FilePickerTarget?>(null) }

    val vpnConsent = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            runtime.startVpn()
        } else {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.vpn_permission_denied))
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
                        snackbarHostState.showSnackbar(context.getString(R.string.vpn_consent_unavailable))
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
                snackbarHostState.showSnackbar(
                    context.getString(R.string.accessibility_settings_unavailable),
                )
            }
        }
    }
    // The manual command runs the script, so the page opens only once the script is in place. The
    // confirmation is a toast because the page covers the App's snackbar.
    val openEngineerMode: () -> Unit = {
        scope.launch {
            val writeFailure = withContext(Dispatchers.IO) {
                try {
                    writeActivationScript(DaemonCommand.script(context.applicationInfo.sourceDir))
                    null
                } catch (failure: IOException) {
                    failure
                } catch (failure: SecurityException) {
                    failure
                }
            }
            val error = if (writeFailure != null) {
                context.getString(
                    R.string.activation_script_failed,
                    DaemonCommand.SCRIPT_PATH,
                    writeFailure.describe(),
                )
            } else {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                    ClipData.newPlainText(
                        context.getString(R.string.activation_manual),
                        DaemonCommand.command(),
                    ),
                )
                try {
                    context.startActivity(engineerModeIntent())
                    Toast.makeText(context, R.string.activation_command_copied, Toast.LENGTH_LONG)
                        .show()
                    null
                } catch (failure: ActivityNotFoundException) {
                    context.getString(R.string.engineer_mode_missing)
                } catch (failure: SecurityException) {
                    context.getString(R.string.engineer_mode_failed, failure.describe())
                }
            }
            if (error != null) snackbarHostState.showSnackbar(error)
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
                    vpnState = vpnState,
                    activation = activation,
                    onActivate = activate,
                    onStartVpn = startVpn,
                    onRepair = ui::repairPermissions,
                    onOpenAccessibility = openAccessibilitySettings,
                    onOpenStatus = openStatus,
                )
            }
            Destination.Apps -> PageFrame(
                title = destination.label,
                actions = {
                    when (ui.appsTab) {
                        AppsTab.MINE -> InstallAction(
                            enabled = snapshot.daemonConnected,
                            busy = ui.busy,
                            onInstall = { filePickerTarget = FilePickerTarget.Install },
                        )
                        AppsTab.SYSTEM -> UpdateAppListAction(
                            enabled = snapshot.daemonConnected &&
                                !ui.busy &&
                                ui.systemBusy.isEmpty() &&
                                ui.appListUpdate !is AppListUpdateState.Review,
                            update = ui.appListUpdate,
                            onStart = ui::startAppListUpdate,
                        )
                    }
                },
            ) {
                AppsScreen(
                    snapshot = snapshot,
                    tab = ui.appsTab,
                    systemApps = ui.systemApps,
                    systemLoading = ui.systemLoading,
                    systemError = ui.systemError,
                    systemBusy = ui.systemBusy,
                    appListUpdate = ui.appListUpdate,
                    busy = ui.busy,
                    onSelectTab = ui::selectAppsTab,
                    onReloadSystemApps = ui::loadSystemApps,
                    onUninstall = ui::uninstall,
                    onUpdateConfig = ui::updateConfig,
                    onInstallSystemApp = ui::installSystemApp,
                    onUpdateSystemApp = ui::updateSystemApp,
                    onUninstallSystemApp = ui::uninstallSystemApp,
                    onOpenStatus = openStatus,
                )
            }
            Destination.Network -> PageFrame(title = destination.label) {
                NetworkScreen(
                    config = config,
                    vpnEnabled = snapshot.state.vpnWanted,
                    vpnState = vpnState,
                    daemonConnected = snapshot.daemonConnected,
                    kernelReload = kernelReload,
                    onEnableVpn = startVpn,
                    onDisableVpn = ui::disableVpn,
                    onReload = ui::reloadVpn,
                    onOpenPanel = { navigator.open(Route.Proxy) },
                    onEditConfig = { navigator.open(Route.Config) },
                    onOpenLocalPolicy = { navigator.open(Route.LocalPolicy) },
                    onFindProcessChange = ui::setFindProcess,
                    onUpdateConfig = ui::updateConfig,
                )
            }
            Destination.Device -> PageFrame(title = destination.label) {
                DeviceScreen(
                    config = config,
                    connected = snapshot.daemonConnected,
                    busy = ui.busy,
                    densityPercent = ui.densityPercent,
                    densityUnavailable = ui.densityUnavailable,
                    onDensityAdjust = ui::adjustDensity,
                    onDensityApply = ui::applyDensity,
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
                    onOpenStatus = openStatus,
                    onOpenLogs = { navigator.open(Route.Logs) },
                    onPickUpdate = { filePickerTarget = FilePickerTarget.Update },
                    onTeardown = ui::teardown,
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
                    activation = activation,
                    onActivate = activate,
                    onOpenAccessibility = openAccessibilitySettings,
                    onOpenEngineerMode = openEngineerMode,
                    onOpenNetwork = { navigator.select(Destination.Network) },
                    onRepair = ui::repairPermissions,
                    onUpdateConfig = ui::updateConfig,
                    onStopDaemon = ui::stopDaemon,
                )
            }
            Route.LocalPolicy -> PageFrame(title = R.string.local_policy_title, onBack = back) {
                LocalPolicyScreen(config = config, onUpdateConfig = ui::updateConfig)
            }
            Route.Logs -> PageFrame(title = R.string.logs_title, onBack = back) {
                LogsScreen(
                    config = config.logCollect,
                    logs = logs,
                    onUpdateConfig = ui::updateConfig,
                    onCaptureNow = ui::captureLogNow,
                    onRefresh = ui::refreshLogs,
                    onClear = ui::clearLogs,
                    onDelete = ui::deleteLog,
                    onOpenSettings = { navigator.open(Route.LogSettings) },
                    onOpenEntry = { navigator.open(Route.LogEntry(it.id)) },
                    matches = ui::logMatches,
                )
            }
            Route.LogSettings -> PageFrame(title = R.string.log_settings_title, onBack = back) {
                LogSettingsScreen(config = config.logCollect, onUpdateConfig = ui::updateConfig)
            }
            is Route.LogEntry -> LogEntryScreen(
                item = logs.items.firstOrNull { it.id == route.id },
                onBack = back,
                onDelete = ui::deleteLog,
                onOpenExternal = ui::openLogExternally,
                loadLog = ui::readLog,
            )
            Route.Proxy -> ProxyScreen(onBack = back)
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
                    FilePickerTarget.Update -> ui.updatePackage(file)
                }
            },
        )
    }
    ui.volumeRequest?.let { request ->
        // Keyed by volume so each request opens a fresh picker in the first file's folder.
        key(request.number) {
            FilePickerDialog(
                title = stringResource(R.string.update_volume_pick, request.number),
                accept = UpdatePackage::isPackageFile,
                onDismiss = { ui.provideVolume(null) },
                onPick = { ui.provideVolume(it) },
                initialDirectory = request.directory,
            )
        }
    }
    ui.trial?.let { trial ->
        DensityTrialDialog(
            trial = trial,
            onConfirm = { ui.confirmTrial(trial) },
            onCancel = { ui.cancelTrial(trial) },
        )
    }
    (ui.appListUpdate as? AppListUpdateState.Review)?.let { review ->
        AppListReviewDialog(
            plan = review.plan,
            blocklist = snapshot.state.appListBlocklist,
            blocklistError = review.blocklistError,
            onSaveBlocklist = ui::saveAppListBlocklist,
            onApply = ui::applyAppList,
            onDismiss = ui::dismissAppListUpdate,
        )
    }
    ui.teardownFailures?.let { result ->
        AlertDialog(
            onDismissRequest = ui::dismissTeardownFailures,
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
                TextButton(onClick = ui::dismissTeardownFailures) {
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

private const val TRIAL_SECONDS = 10
