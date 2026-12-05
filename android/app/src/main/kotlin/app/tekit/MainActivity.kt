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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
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

/** Dialogs opened from a tab's top bar. */
private enum class TabDialog { APK, CATALOGS, MOCKS }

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
    var editingConfig by rememberSaveable { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<TabDialog?>(null) }
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val reload by VpnController.kernelReload.collectAsStateWithLifecycle()
    val reloadEnabled = vpnState is VpnState.Running && reload !is KernelReloadState.Running
    LaunchedEffect(pendingApk) {
        if (pendingApk != null) {
            tab = Tab.APPS
            editingConfig = false
            apps.installLocalApk(pendingApk)
            onApkConsumed()
        }
    }
    when (dialog) {
        TabDialog.APK -> FilePickerDialog(
            title = stringResource(R.string.apps_install_apk),
            extensions = setOf(".apk"),
            onDismiss = { dialog = null },
            onPick = { file ->
                dialog = null
                apps.installLocalApk(file)
            },
        )
        TabDialog.CATALOGS -> CatalogsDialog(config = config, onDismiss = { dialog = null })
        TabDialog.MOCKS -> MocksDialog(config = config, onDismiss = { dialog = null })
        null -> Unit
    }
    val select = { item: Tab ->
        tab = item
        editingConfig = false
    }
    // Below the portrait navigation bar the bar itself pads for the system navigation bar.
    val page: @Composable (Modifier, WindowInsets) -> Unit = { modifier, insets ->
        if (editingConfig) {
            // The configuration editor owns its top bar, back handling and unsaved-changes dialog.
            ConfigEditorScreen(onBack = { editingConfig = false }, modifier = modifier)
        } else {
            Scaffold(
                modifier = modifier,
                contentWindowInsets = insets,
                topBar = {
                    MainTopBar(
                        tab = tab,
                        onDialog = { dialog = it },
                        onEditConfig = { editingConfig = true },
                        onReload = { VpnController.reload(context) },
                        reloadEnabled = reloadEnabled,
                    )
                },
            ) { padding ->
                Box(Modifier.padding(padding).fillMaxSize()) {
                    when (tab) {
                        Tab.STATUS -> StatusScreen(gate = gate)
                        Tab.APPS -> AppsScreen(apps = apps)
                        Tab.NETWORK -> ProxyScreen()
                        Tab.SYSTEM -> SystemScreen(config = config)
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
                if (!editingConfig) {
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopBar(
    tab: Tab,
    onDialog: (TabDialog) -> Unit,
    onEditConfig: () -> Unit,
    onReload: () -> Unit,
    reloadEnabled: Boolean,
) {
    TopAppBar(
        title = { Text(stringResource(if (tab == Tab.STATUS) R.string.app_name else tab.label)) },
        actions = {
            when (tab) {
                Tab.APPS -> {
                    TopBarAction(R.drawable.ic_folder, R.string.catalogs_title) { onDialog(TabDialog.CATALOGS) }
                    TopBarAction(R.drawable.ic_add, R.string.apps_install_apk) { onDialog(TabDialog.APK) }
                }
                Tab.NETWORK -> {
                    TopBarAction(R.drawable.ic_settings, R.string.mocks_title) { onDialog(TabDialog.MOCKS) }
                    TopBarAction(R.drawable.ic_edit, R.string.proxy_edit_config, onClick = onEditConfig)
                    TopBarAction(R.drawable.ic_refresh, R.string.proxy_reload_kernel, reloadEnabled, onReload)
                }
                Tab.STATUS, Tab.SYSTEM -> Unit
            }
        },
    )
}

@Composable
private fun TopBarAction(
    @DrawableRes icon: Int,
    @StringRes description: Int,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(painter = painterResource(icon), contentDescription = stringResource(description))
    }
}
