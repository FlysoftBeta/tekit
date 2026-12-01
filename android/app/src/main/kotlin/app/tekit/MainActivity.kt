package app.tekit

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import app.tekit.ui.DetailTopBar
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

private enum class Tab(@StringRes val label: Int, @DrawableRes val icon: Int) {
    HOME(R.string.tab_home, R.drawable.ic_home),
    APPS(R.string.tab_apps, R.drawable.ic_apps),
    PROXY(R.string.tab_proxy, R.drawable.ic_proxy),
    SETTINGS(R.string.settings_title, R.drawable.ic_settings),
}

private enum class Detail(@StringRes val title: Int) {
    CONFIG(R.string.config_title),
    ENVIRONMENT(R.string.environment_title),
    REPAIR(R.string.repair_title),
}

private val tabSaver = Saver<Tab, String>(
    save = { it.name },
    restore = { value -> Tab.entries.firstOrNull { it.name == value } ?: Tab.HOME },
)

private val detailSaver = Saver<Detail?, String>(
    save = { it?.name.orEmpty() },
    restore = { value -> Detail.entries.firstOrNull { it.name == value } },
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
        StartupCoordinator.start(context)
        gate.startMonitoring()
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                EngineerModeActivation.refreshEnabled(context)
                gate.refresh()
                apps.refreshLocal()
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
    val permissionsSatisfied = gateState.snapshot?.satisfied == true
    LaunchedEffect(permissionsSatisfied) {
        if (permissionsSatisfied) enteredMain = true
    }
    if (!enteredMain && !permissionsSatisfied) {
        PermissionGateScreen(gate)
    } else {
        TekitApp(
            pendingApk = pendingApk,
            onApkConsumed = onApkConsumed,
            apps = apps,
            gate = gate,
            permission = gateState,
        )
    }
}

@Composable
private fun TekitApp(
    pendingApk: Uri?,
    onApkConsumed: () -> Unit,
    apps: AppListViewModel,
    gate: PermissionGateViewModel,
    permission: PermissionGateUiState,
) {
    val context = LocalContext.current
    var tab by rememberSaveable(stateSaver = tabSaver) { mutableStateOf(Tab.HOME) }
    var detail by rememberSaveable(stateSaver = detailSaver) { mutableStateOf<Detail?>(null) }
    var showApkPicker by remember { mutableStateOf(false) }
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val reload by VpnController.kernelReload.collectAsStateWithLifecycle()
    val reloadEnabled = vpnState is VpnState.Running && reload !is KernelReloadState.Running
    LaunchedEffect(pendingApk) {
        if (pendingApk != null) {
            tab = Tab.APPS
            detail = null
            apps.installLocalApk(pendingApk)
            onApkConsumed()
        }
    }
    if (showApkPicker) {
        FilePickerDialog(
            title = stringResource(R.string.apps_install_apk),
            extensions = setOf(".apk"),
            onDismiss = { showApkPicker = false },
            onPick = { file ->
                showApkPicker = false
                apps.installLocalApk(file)
            },
        )
    }
    // The configuration editor owns its top bar and its unsaved-changes dialog.
    BackHandler(enabled = detail != null && detail != Detail.CONFIG) { detail = null }
    BoxWithConstraintsCompat { landscape ->
        if (landscape) {
            Row(Modifier.fillMaxSize()) {
                // The rail pads its content for the system bars itself; insetting the modifier
                // would shrink the rail surface and leave the bar areas unpainted.
                NavigationRail(modifier = Modifier.fillMaxHeight()) {
                    Tab.entries.forEach { item ->
                        NavigationRailItem(
                            selected = tab == item,
                            onClick = {
                                tab = item
                                detail = null
                            },
                            icon = { Icon(painterResource(item.icon), contentDescription = null) },
                            label = { Text(stringResource(item.label)) },
                        )
                    }
                }
                if (detail == Detail.CONFIG) {
                    ConfigEditorScreen(
                        onBack = { detail = null },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Scaffold(
                        modifier = Modifier.weight(1f),
                        topBar = {
                            if (detail == null) {
                                MainTopBar(
                                    tab = tab,
                                    onImportApk = { showApkPicker = true },
                                    onEditConfig = { detail = Detail.CONFIG },
                                    onReload = { VpnController.reload(context) },
                                    reloadEnabled = reloadEnabled,
                                )
                            } else {
                                DetailTopBar(title = detail!!.title, onBack = { detail = null })
                            }
                        },
                    ) { padding ->
                        Box(Modifier.padding(padding).fillMaxSize()) {
                            Content(
                                tab = tab,
                                detail = detail,
                                apps = apps,
                                gate = gate,
                                permission = permission,
                                onFix = { detail = Detail.REPAIR },
                                onApps = { tab = Tab.APPS },
                                onEnvironment = { detail = Detail.ENVIRONMENT },
                            )
                        }
                    }
                }
            }
        } else if (detail == Detail.CONFIG) {
            ConfigEditorScreen(
                onBack = { detail = null },
                modifier = Modifier.fillMaxSize(),
            )
        } else if (detail != null) {
            Scaffold(
                topBar = { DetailTopBar(title = detail!!.title, onBack = { detail = null }) },
            ) { padding ->
                Box(Modifier.padding(padding).fillMaxSize()) {
                    Content(
                        tab = tab,
                        detail = detail,
                        apps = apps,
                        gate = gate,
                        permission = permission,
                        onFix = { detail = Detail.REPAIR },
                        onApps = { tab = Tab.APPS },
                        onEnvironment = { detail = Detail.ENVIRONMENT },
                    )
                }
            }
        } else {
            Scaffold(
                topBar = {
                    MainTopBar(
                        tab = tab,
                        onImportApk = { showApkPicker = true },
                        onEditConfig = { detail = Detail.CONFIG },
                        onReload = { VpnController.reload(context) },
                        reloadEnabled = reloadEnabled,
                    )
                },
                bottomBar = {
                    NavigationBar {
                        Tab.entries.forEach { item ->
                            NavigationBarItem(
                                selected = tab == item,
                                onClick = { tab = item },
                                icon = { Icon(painterResource(item.icon), contentDescription = null) },
                                label = { Text(stringResource(item.label)) },
                            )
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.padding(padding).fillMaxSize()) {
                    Content(
                        tab = tab,
                        detail = null,
                        apps = apps,
                        gate = gate,
                        permission = permission,
                        onFix = { detail = Detail.REPAIR },
                        onApps = { tab = Tab.APPS },
                        onEnvironment = { detail = Detail.ENVIRONMENT },
                    )
                }
            }
        }
    }
}

@Composable
private fun Content(
    tab: Tab,
    detail: Detail?,
    apps: AppListViewModel,
    gate: PermissionGateViewModel,
    permission: PermissionGateUiState,
    onFix: () -> Unit,
    onApps: () -> Unit,
    onEnvironment: () -> Unit,
) {
    when (detail) {
        Detail.CONFIG -> Unit
        Detail.ENVIRONMENT -> EnvironmentScreen()
        Detail.REPAIR -> PermissionContent(
            viewModel = gate,
            onEnvironment = onEnvironment,
        )
        null -> when (tab) {
            Tab.HOME -> HomeScreen(
                apps = apps,
                permission = permission,
                onFix = onFix,
                onApps = onApps,
            )
            Tab.APPS -> AppsScreen(apps = apps)
            Tab.PROXY -> ProxyScreen()
            Tab.SETTINGS -> SettingsScreen(onEnvironment = onEnvironment)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopBar(
    tab: Tab,
    onImportApk: () -> Unit,
    onEditConfig: () -> Unit,
    onReload: () -> Unit,
    reloadEnabled: Boolean,
) {
    TopAppBar(
        title = {
            Text(
                stringResource(
                    when (tab) {
                        Tab.HOME -> R.string.app_name
                        Tab.APPS -> R.string.apps_title
                        Tab.PROXY -> R.string.proxy_title
                        Tab.SETTINGS -> R.string.settings_title
                    },
                ),
            )
        },
        actions = {
            when (tab) {
                Tab.APPS -> IconButton(onClick = onImportApk) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add),
                        contentDescription = stringResource(R.string.apps_install_apk),
                    )
                }
                Tab.PROXY -> {
                    IconButton(onClick = onEditConfig) {
                        Icon(
                            painter = painterResource(R.drawable.ic_edit),
                            contentDescription = stringResource(R.string.proxy_edit_config),
                        )
                    }
                    IconButton(onClick = onReload, enabled = reloadEnabled) {
                        Icon(
                            painter = painterResource(R.drawable.ic_refresh),
                            contentDescription = stringResource(R.string.proxy_reload_kernel),
                        )
                    }
                }
                Tab.HOME, Tab.SETTINGS -> Unit
            }
        },
    )
}

@Composable
private fun BoxWithConstraintsCompat(content: @Composable (Boolean) -> Unit) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        content(maxWidth > maxHeight)
    }
}
