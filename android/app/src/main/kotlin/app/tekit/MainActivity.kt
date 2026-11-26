package app.tekit

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingApk = intent.apkUri()
    }

    private fun Intent.apkUri(): Uri? {
        if (action != Intent.ACTION_VIEW) return null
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

private enum class Detail { ENVIRONMENT, SETTINGS }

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
    LaunchedEffect(Unit) {
        EngineerModeActivation.refreshEnabled(context)
        StartupCoordinator.start(context)
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                EngineerModeActivation.refreshEnabled(context)
                gate.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(gateState.daemonConnected) {
        if (gateState.daemonConnected) gate.refresh()
    }
    val enterMain = gateState.snapshot?.satisfied == true &&
        (!gateState.daemonConnected || gateState.fromDaemon)
    if (enterMain) {
        TekitApp(pendingApk = pendingApk, onApkConsumed = onApkConsumed, apps = apps)
    } else {
        PermissionGateScreen(gate)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TekitApp(pendingApk: Uri?, onApkConsumed: () -> Unit, apps: AppListViewModel) {
    var tab by rememberSaveable(stateSaver = tabSaver) { mutableStateOf(Tab.HOME) }
    var detail by rememberSaveable(stateSaver = detailSaver) { mutableStateOf<Detail?>(null) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) apps.importLocalApk(uri)
    }
    LaunchedEffect(pendingApk) {
        if (pendingApk != null) {
            tab = Tab.APPS
            detail = null
            apps.importLocalApk(pendingApk)
            onApkConsumed()
        }
    }
    when (detail) {
        Detail.ENVIRONMENT -> EnvironmentScreen(onBack = { detail = null })
        Detail.SETTINGS -> SettingsScreen(
            onBack = { detail = null },
            onEnvironment = { detail = Detail.ENVIRONMENT },
        )
        null -> Scaffold(
            topBar = {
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
                            IconButton(onClick = { importLauncher.launch(arrayOf(APK_MIME_TYPE)) }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_add),
                                    contentDescription = stringResource(R.string.apps_install_apk),
                                )
                            }
                        }
                        IconButton(onClick = { detail = Detail.SETTINGS }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_settings),
                                contentDescription = stringResource(R.string.apps_open_settings),
                            )
                        }
                    },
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
                when (tab) {
                    Tab.HOME -> HomeScreen(
                        apps = apps,
                        onApps = { tab = Tab.APPS },
                        onEnvironment = { detail = Detail.ENVIRONMENT },
                    )
                    Tab.APPS -> AppsScreen(apps = apps)
                }
            }
        }
    }
}
