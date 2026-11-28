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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.DetailTopBar
import app.tekit.ui.TekitTheme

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
}

private enum class Detail(@StringRes val title: Int) {
    SETTINGS(R.string.settings_title),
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
    var tab by rememberSaveable(stateSaver = tabSaver) { mutableStateOf(Tab.HOME) }
    var detail by rememberSaveable(stateSaver = detailSaver) { mutableStateOf<Detail?>(null) }
    var showApkPicker by remember { mutableStateOf(false) }
    LaunchedEffect(pendingApk) {
        if (pendingApk != null) {
            tab = Tab.APPS
            detail = null
            apps.importLocalApk(pendingApk)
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
                apps.importLocalApk(file)
            },
        )
    }
    BackHandler(enabled = detail != null) { detail = null }
    BoxWithConstraintsCompat { landscape ->
        if (landscape) {
            Row(Modifier.fillMaxSize()) {
                NavigationRail(
                    modifier = Modifier
                        .fillMaxHeight()
                        .windowInsetsPadding(WindowInsets.systemBars),
                ) {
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
                Scaffold(
                    modifier = Modifier.weight(1f),
                    topBar = {
                        if (detail == null) {
                            MainTopBar(
                                tab = tab,
                                onImportApk = { showApkPicker = true },
                                onSettings = { detail = Detail.SETTINGS },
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
                        onSettings = { detail = Detail.SETTINGS },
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
        Detail.SETTINGS -> SettingsScreen(onEnvironment = onEnvironment)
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
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopBar(tab: Tab, onImportApk: () -> Unit, onSettings: () -> Unit) {
    TopAppBar(
        title = {
            Text(
                stringResource(
                    if (tab == Tab.HOME) R.string.app_name else R.string.apps_title,
                ),
            )
        },
        actions = {
            if (tab == Tab.APPS) {
                IconButton(onClick = onImportApk) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add),
                        contentDescription = stringResource(R.string.apps_install_apk),
                    )
                }
            }
            IconButton(onClick = onSettings) {
                Icon(
                    painter = painterResource(R.drawable.ic_settings),
                    contentDescription = stringResource(R.string.apps_open_settings),
                )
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
