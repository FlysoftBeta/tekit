package app.tekit.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Settings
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
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.UpdatePackage
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Compose shell: one Scaffold with four destinations, a bottom bar in portrait and a rail in
 * landscape. It reads the published product snapshot and owns only screen-local state in
 * [TekitUiState].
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

    var destinationName by rememberSaveable { mutableStateOf(Destination.Status.name) }
    val destination = Destination.valueOf(destinationName)

    // A detail screen replaces the tab content; the enum name keeps the state saveable.
    var detailName by rememberSaveable { mutableStateOf<String?>(null) }
    val detail = detailName?.let { Detail.valueOf(it) }
    // The panel and the editor belong to the Network tab, so back returns there.
    val closeDetail: () -> Unit = {
        if (detail == Detail.Proxy || detail == Detail.Config) {
            destinationName = Destination.Network.name
        }
        detailName = null
    }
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

    // The APK dialogs run the App's own browser; the system document picker does not work on the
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
    val activate: () -> Unit = {
        activity?.let { ActivationController.activate(it) }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                if (detail == null) {
                    DestinationTopBar(title = destination.label) {
                        DestinationActions(
                            destination = destination,
                            installEnabled = snapshot.daemonConnected && !ui.busy,
                            reloadEnabled = vpnState is VpnState.Running &&
                                kernelReload !is KernelReloadState.Running,
                            onRefresh = ui::refresh,
                            onInstall = { filePickerTarget = FilePickerTarget.Install },
                            onReloadKernel = ui::reloadVpn,
                            onOpenLogs = { detailName = Detail.Logs.name },
                        )
                    }
                }
            },
            bottomBar = {
                if (!landscape && detail == null) {
                    NavigationBar {
                        Destination.entries.forEach { item ->
                            DestinationItem(
                                destination = item,
                                selected = item == destination,
                                onClick = { destinationName = item.name },
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (landscape && detail == null) {
                    NavigationRail {
                        Destination.entries.forEach { item ->
                            DestinationRailItem(
                                destination = item,
                                selected = item == destination,
                                onClick = { destinationName = item.name },
                            )
                        }
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    when (detail) {
                        Detail.Logs -> LogCollectScreen(
                            config = snapshot.state.config.logCollect,
                            logs = logs,
                            onBack = closeDetail,
                            onUpdateConfig = ui::updateConfig,
                            onCaptureNow = ui::captureLogNow,
                            onRefresh = ui::refreshLogs,
                            onClear = ui::clearLogs,
                            onDelete = ui::deleteLog,
                            loadLog = ui::readLog,
                        )
                        Detail.Proxy -> ProxyScreen(onBack = closeDetail)
                        Detail.Config -> ConfigEditorScreen(onBack = closeDetail)
                        null -> when (destination) {
                            Destination.Status -> StatusScreen(
                                snapshot = snapshot,
                                vpnState = vpnState,
                                activationMessage = activationMessage,
                                activationRunning = activationRunning,
                                accessibilityConnected = accessibilityConnected,
                                onActivate = activate,
                                onRefresh = ui::refresh,
                                onOpenAccessibility = openAccessibilitySettings,
                                onRepair = ui::repairPermissions,
                            )
                            Destination.Apps -> AppsScreen(
                                snapshot = snapshot,
                                busy = ui.busy,
                                onInstall = { filePickerTarget = FilePickerTarget.Install },
                                onUninstall = ui::uninstall,
                            )
                            Destination.Network -> NetworkScreen(
                                vpnState = vpnState,
                                kernelReload = kernelReload,
                                onStart = startVpn,
                                onStop = ui::stopVpn,
                                onReload = ui::reloadVpn,
                                onOpenPanel = { detailName = Detail.Proxy.name },
                                onEditConfig = { detailName = Detail.Config.name },
                            )
                            Destination.System -> SystemScreen(
                                snapshot = snapshot,
                                busy = ui.busy,
                                densityPercent = ui.densityPercent,
                                densityUnavailable = ui.densityUnavailable,
                                densityLoading = ui.densityLoading,
                                onDensityAdjust = ui::adjustDensity,
                                onDensityApply = ui::applyDensity,
                                onUpdateConfig = ui::updateConfig,
                                onFindProcessChange = ui::setFindProcess,
                                onPickUpdate = { filePickerTarget = FilePickerTarget.Update },
                                onTeardown = ui::teardown,
                                onStopDaemon = ui::stopDaemon,
                                onLogCollect = { detailName = Detail.Logs.name },
                                onLocalAdmin = { ui.startLocalAdmin(vpnState is VpnState.Running) },
                                logItemCount = logs.items.size,
                                logsCollecting = logs.collecting,
                            )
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
                    FilePickerTarget.Install -> R.string.action_install_apk
                    FilePickerTarget.Update -> R.string.system_update_pick
                },
            ),
            accept = when (target) {
                FilePickerTarget.Install -> ::isApkFile
                FilePickerTarget.Update -> UpdatePackage::isPackageFile
            },
            onDismiss = { filePickerTarget = null },
            onPick = { file ->
                filePickerTarget = null
                when (target) {
                    FilePickerTarget.Install -> ui.installApk(Uri.fromFile(file))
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

private enum class Destination(@StringRes val label: Int, val icon: ImageVector) {
    Status(R.string.tab_status, Icons.Outlined.Dashboard),
    Apps(R.string.tab_apps, Icons.Outlined.Apps),
    Network(R.string.tab_network, Icons.Outlined.Lan),
    System(R.string.tab_system, Icons.Outlined.Settings),
}

/** A full-screen page above the tabs; its name is the saveable route. */
private enum class Detail {
    Logs,
    Proxy,
    Config,
}

/** The actions that apply to the destination currently shown under the top bar. */
@Composable
private fun RowScope.DestinationActions(
    destination: Destination,
    installEnabled: Boolean,
    reloadEnabled: Boolean,
    onRefresh: () -> Unit,
    onInstall: () -> Unit,
    onReloadKernel: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    when (destination) {
        Destination.Status -> IconButton(onClick = onRefresh) {
            Icon(Icons.Outlined.Refresh, contentDescription = stringResource(R.string.action_refresh))
        }
        Destination.Apps -> IconButton(onClick = onInstall, enabled = installEnabled) {
            Icon(Icons.Outlined.Add, contentDescription = stringResource(R.string.action_install_apk))
        }
        Destination.Network -> IconButton(onClick = onReloadKernel, enabled = reloadEnabled) {
            Icon(
                Icons.Outlined.RestartAlt,
                contentDescription = stringResource(R.string.action_reload_kernel),
            )
        }
        Destination.System -> IconButton(onClick = onOpenLogs) {
            Icon(Icons.AutoMirrored.Outlined.ReceiptLong, contentDescription = stringResource(R.string.action_open_logs))
        }
    }
}

@Composable
private fun RowScope.DestinationItem(
    destination: Destination,
    selected: Boolean,
    onClick: () -> Unit,
) {
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        icon = { Icon(destination.icon, contentDescription = null) },
        label = { Text(stringResource(destination.label)) },
    )
}

@Composable
private fun DestinationRailItem(
    destination: Destination,
    selected: Boolean,
    onClick: () -> Unit,
) {
    NavigationRailItem(
        selected = selected,
        onClick = onClick,
        icon = { Icon(destination.icon, contentDescription = null) },
        label = { Text(stringResource(destination.label)) },
    )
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

private fun isApkFile(name: String): Boolean = name.endsWith(".apk", ignoreCase = true)

private const val TRIAL_SECONDS = 10
