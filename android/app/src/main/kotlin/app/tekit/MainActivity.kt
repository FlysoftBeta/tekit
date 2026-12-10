package app.tekit

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.install.LocalApkStager
import app.tekit.state.AppListViewModel
import app.tekit.state.ConfigViewModel
import app.tekit.state.PermissionGateScreen
import app.tekit.state.PermissionGateViewModel
import app.tekit.state.SystemdConnection
import app.tekit.state.connected
import app.tekit.state.running
import app.tekit.ui.AlwaysRunAppsScreen
import app.tekit.ui.AppsScreen
import app.tekit.ui.ConfigEditorScreen
import app.tekit.ui.DisplayTrialDialog
import app.tekit.ui.FilePickerDialog
import app.tekit.ui.LogCollectScreen
import app.tekit.ui.ManagedAppsScreen
import app.tekit.ui.ProxyScreen
import app.tekit.ui.StatusScreen
import app.tekit.ui.SystemScreen
import app.tekit.ui.TekitTheme
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState

private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

class MainActivity : ComponentActivity() {
    private var pendingApk by mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) pendingApk = intent?.apkUri()
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                Root(pendingApk = pendingApk, onApkConsumed = { pendingApk = null })
                DisplayTrialDialog()
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        pendingApk = intent.apkUri()
    }

    private fun android.content.Intent.apkUri(): Uri? {
        if (action != android.content.Intent.ACTION_VIEW) return null
        val uri = data ?: return null
        val type = type ?: runCatching { contentResolver.getType(uri) }.getOrNull()
        return uri.takeIf {
            type == APK_MIME_TYPE || uri.lastPathSegment?.endsWith(".apk", ignoreCase = true) == true
        }
    }
}

/** The four areas; each owns its own top-bar actions. */
private enum class Tab(@StringRes val label: Int, @DrawableRes val icon: Int) {
    STATUS(R.string.tab_status, R.drawable.ic_home),
    APPS(R.string.tab_apps, R.drawable.ic_apps),
    NETWORK(R.string.tab_network, R.drawable.ic_proxy),
    SYSTEM(R.string.tab_system, R.drawable.ic_system),
}

/** Full-screen pages that replace the tabs until the user goes back. */
private enum class Detail { CONFIG_EDITOR, MANAGED_APPS, ALWAYS_RUN_APPS, LOG_COLLECT }

/** Dialogs opened from a tab's top bar. */
private enum class TabDialog { APK }

private val tabSaver = Saver<Tab, String>(
    save = { it.name },
    restore = { value -> Tab.entries.firstOrNull { it.name == value } ?: Tab.STATUS },
)

@Composable
private fun Root(pendingApk: Uri?, onApkConsumed: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val gate: PermissionGateViewModel = viewModel()
    val gateState by gate.state.collectAsStateWithLifecycle()
    val apps: AppListViewModel = viewModel()
    var enteredMain by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        EngineerModeActivation.refreshEnabled(context)
        gate.startMonitoring()
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                EngineerModeActivation.refreshEnabled(context)
                gate.refresh()
                apps.reload()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            gate.stopMonitoring()
        }
    }
    LaunchedEffect(gateState.daemonConnected) {
        if (gateState.daemonConnected) gate.refresh()
    }
    val permissionsSatisfied = gateState.snapshot?.missing == false
    LaunchedEffect(permissionsSatisfied) {
        if (permissionsSatisfied) enteredMain = true
    }
    if (!enteredMain && !permissionsSatisfied) {
        PermissionGateScreen(gate)
    } else {
        TekitApp(pendingApk = pendingApk, onApkConsumed = onApkConsumed, apps = apps, gate = gate)
    }
}

@Composable
private fun TekitApp(
    pendingApk: Uri?,
    onApkConsumed: () -> Unit,
    apps: AppListViewModel,
    gate: PermissionGateViewModel,
) {
    val context = LocalContext.current
    val config: ConfigViewModel = viewModel()
    var tab by rememberSaveable(stateSaver = tabSaver) { mutableStateOf(Tab.STATUS) }
    var detail by rememberSaveable { mutableStateOf<Detail?>(null) }
    var dialog by remember { mutableStateOf<TabDialog?>(null) }
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val reload by VpnController.kernelReload.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val appsState by apps.state.collectAsStateWithLifecycle()
    LaunchedEffect(pendingApk) {
        if (pendingApk != null) {
            tab = Tab.APPS
            detail = null
            apps.installLocalApk(pendingApk)
            onApkConsumed()
        }
    }
    when (dialog) {
        TabDialog.APK -> FilePickerDialog(
            title = stringResource(R.string.apps_install_apk),
            accept = LocalApkStager::isInstallable,
            onDismiss = { dialog = null },
            onPick = { file ->
                dialog = null
                apps.installLocalApk(file)
            },
        )
        null -> Unit
    }
    val select = { item: Tab ->
        tab = item
        detail = null
    }
    // Below the portrait navigation bar the bar itself pads for the system navigation bar.
    val page: @Composable (Modifier, WindowInsets) -> Unit = { modifier, insets ->
        val back = { detail = null }
        when (detail) {
            // Each detail page owns its top bar and back handling.
            Detail.CONFIG_EDITOR -> ConfigEditorScreen(onBack = back, modifier = modifier)
            Detail.MANAGED_APPS -> ManagedAppsScreen(onBack = back, modifier = modifier)
            Detail.ALWAYS_RUN_APPS -> AlwaysRunAppsScreen(config = config, onBack = back, modifier = modifier)
            Detail.LOG_COLLECT -> LogCollectScreen(config = config, onBack = back, modifier = modifier)
            null -> {
                Scaffold(
                    modifier = modifier,
                    contentWindowInsets = insets,
                    topBar = {
                        MainTopBar(
                            tab = tab,
                            daemonConnected = connection.connected,
                            appListUpdating = appsState.update.running,
                            vpnRunning = vpnState is VpnState.Running,
                            reloading = reload is KernelReloadState.Running,
                            onDialog = { dialog = it },
                            onUpdateAppList = apps::updateAppList,
                            onEditConfig = { detail = Detail.CONFIG_EDITOR },
                            onReload = { VpnController.reload(context) },
                        )
                    },
                ) { padding ->
                    Box(Modifier.padding(padding).fillMaxSize()) {
                        when (tab) {
                            Tab.STATUS -> StatusScreen(gate = gate)
                            Tab.APPS -> AppsScreen(apps = apps)
                            Tab.NETWORK -> ProxyScreen()
                            Tab.SYSTEM -> SystemScreen(
                                config = config,
                                onManagedApps = { detail = Detail.MANAGED_APPS },
                                onAlwaysRunApps = { detail = Detail.ALWAYS_RUN_APPS },
                                onLogCollect = { detail = Detail.LOG_COLLECT },
                            )
                        }
                    }
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize()) {
                // The rail pads its content for the system bars itself; insetting the modifier
                // would shrink the rail surface and leave the bar areas unpainted.
                NavigationRail(modifier = Modifier.fillMaxHeight()) {
                    Tab.entries.forEach { item ->
                        NavigationRailItem(
                            selected = tab == item,
                            onClick = { select(item) },
                            icon = { Icon(painterResource(item.icon), contentDescription = null) },
                            label = { Text(stringResource(item.label)) },
                        )
                    }
                }
                page(Modifier.weight(1f), ScaffoldDefaults.contentWindowInsets)
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                page(
                    Modifier.weight(1f),
                    ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                )
                if (detail == null) {
                    NavigationBar {
                        Tab.entries.forEach { item ->
                            NavigationBarItem(
                                selected = tab == item,
                                onClick = { select(item) },
                                icon = { Icon(painterResource(item.icon), contentDescription = null) },
                                label = { Text(stringResource(item.label)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Each tab's actions; an action that cannot work in the current state is not shown. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopBar(
    tab: Tab,
    daemonConnected: Boolean,
    appListUpdating: Boolean,
    vpnRunning: Boolean,
    reloading: Boolean,
    onDialog: (TabDialog) -> Unit,
    onUpdateAppList: () -> Unit,
    onEditConfig: () -> Unit,
    onReload: () -> Unit,
) {
    TopAppBar(
        title = { Text(stringResource(if (tab == Tab.STATUS) R.string.app_name else tab.label)) },
        actions = {
            when (tab) {
                Tab.APPS -> if (daemonConnected) {
                    TopBarAction(R.drawable.ic_sync, R.string.apps_update_system_apps, !appListUpdating, onUpdateAppList)
                    TopBarAction(R.drawable.ic_add, R.string.apps_install_apk) { onDialog(TabDialog.APK) }
                }
                Tab.NETWORK -> {
                    TopBarAction(R.drawable.ic_edit, R.string.proxy_edit_config, onClick = onEditConfig)
                    if (vpnRunning) {
                        TopBarAction(R.drawable.ic_refresh, R.string.proxy_reload_kernel, !reloading, onReload)
                    }
                }
                Tab.STATUS, Tab.SYSTEM -> Unit
            }
        },
    )
}

/** An icon action whose name shows as a tooltip on long press. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopBarAction(
    @DrawableRes icon: Int,
    @StringRes description: Int,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val label = stringResource(description)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(painter = painterResource(icon), contentDescription = label)
        }
    }
}
