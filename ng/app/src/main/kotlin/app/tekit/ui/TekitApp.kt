package app.tekit.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ActivationController
import app.tekit.ProductRuntime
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

    val installPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(ui::installApk)
    }
    val updatePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(ui::updateApk)
    }
    val vpnConsent = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            runtime.startVpn()
        } else {
            scope.launch { snackbarHostState.showSnackbar("未授予 VPN 权限") }
        }
    }

    val pickApk: (ActivityResultLauncher<Array<String>>) -> Unit = { launcher ->
        try {
            launcher.launch(arrayOf(APK_MIME, OCTET_MIME))
        } catch (failure: ActivityNotFoundException) {
            scope.launch { snackbarHostState.showSnackbar("没有可用的文件选择器") }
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
                    scope.launch { snackbarHostState.showSnackbar("没有可用的 VPN 授权界面") }
                }
            }
        }
    }
    val openAccessibilitySettings: () -> Unit = {
        try {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (failure: ActivityNotFoundException) {
            scope.launch { snackbarHostState.showSnackbar("无法打开无障碍设置") }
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
                                onInstall = { pickApk(installPicker) },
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
                                onPickUpdate = { pickApk(updatePicker) },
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
            title = { Text("teardown 未完成") },
            text = {
                Text("以下项目失败，tekit 未被卸载，可以重试：\n${teardownFailuresText(result)}")
            },
            confirmButton = {
                TextButton(onClick = ui::dismissTeardownFailures) { Text("知道了") }
            },
        )
    }
}

private enum class Destination(val label: String, val glyph: String) {
    Status("状态", "◉"),
    Apps("应用", "▣"),
    Network("网络", "⇄"),
    System("系统", "⚙"),
}

/** A full-screen page above the tabs; its name is the saveable route. */
private enum class Detail {
    Logs,
    Proxy,
    Config,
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
        icon = { Text(destination.glyph) },
        label = { Text(destination.label) },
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
        icon = { Text(destination.glyph) },
        label = { Text(destination.label) },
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
        title = { Text("$TRIAL_SECONDS 秒内确认") },
        text = {
            Text(
                "显示密度已临时调整为 ${trial.targetDensity} dpi（${trial.percent}%）。\n" +
                    "$seconds 秒内确认，否则自动恢复。",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("确认") }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("取消") }
        },
    )
}

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

private const val APK_MIME = "application/vnd.android.package-archive"
private const val OCTET_MIME = "application/octet-stream"
private const val TRIAL_SECONDS = 10
