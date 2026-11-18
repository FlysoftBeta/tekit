package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.StatusChip
import app.tekit.ui.TekitTheme
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                TekitApp(applicationInfo.sourceDir)
            }
        }
    }
}

private enum class Destination(val label: Int, val icon: Int) {
    Topology(R.string.tab_topology, R.drawable.ic_topology),
    Capabilities(R.string.tab_capabilities, R.drawable.ic_capabilities),
    Vpn(R.string.tab_vpn, R.drawable.ic_vpn),
}

private sealed interface Screen {
    data object Main : Screen
    data object Dashboard : Screen
    data object ProfileEditor : Screen
}

private val screenSaver = Saver<Screen, String>(
    save = {
        when (it) {
            Screen.Main -> "main"
            Screen.Dashboard -> "dashboard"
            Screen.ProfileEditor -> "profile"
        }
    },
    restore = {
        when (it) {
            "main" -> Screen.Main
            "dashboard" -> Screen.Dashboard
            "profile" -> Screen.ProfileEditor
            else -> null
        }
    },
)

@Composable
private fun TekitApp(
    apkPath: String,
    capabilities: CapabilitiesViewModel = viewModel(),
) {
    var screen by rememberSaveable(stateSaver = screenSaver) { mutableStateOf<Screen>(Screen.Main) }
    var selected by rememberSaveable { mutableIntStateOf(Destination.Topology.ordinal) }
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    when (screen) {
        Screen.Main -> MainScreen(
            apkPath = apkPath,
            selected = selected,
            onSelect = { selected = it },
            capabilities = capabilities,
            vpnState = vpnState,
            onDashboard = { screen = Screen.Dashboard },
            onProfile = { screen = Screen.ProfileEditor },
        )
        Screen.Dashboard -> {
            val back = { screen = Screen.Main }
            BackHandler(onBack = back)
            DashboardScreen(vpnState, onBack = back)
        }
        Screen.ProfileEditor -> ProfileEditorScreen(viewModel(), onBack = { screen = Screen.Main })
    }
}

@Composable
private fun MainScreen(
    apkPath: String,
    selected: Int,
    onSelect: (Int) -> Unit,
    capabilities: CapabilitiesViewModel,
    vpnState: VpnState,
    onDashboard: () -> Unit,
    onProfile: () -> Unit,
) {
    val engState by EngConnection.state.collectAsStateWithLifecycle()
    val engConnected = engState.connection is Connection.Connected
    Scaffold(
        topBar = { TekitTopBar(engState) },
        bottomBar = {
            NavigationBar {
                for (destination in Destination.entries) {
                    NavigationBarItem(
                        selected = selected == destination.ordinal,
                        onClick = { onSelect(destination.ordinal) },
                        icon = { Icon(painterResource(destination.icon), contentDescription = null) },
                        label = { Text(stringResource(destination.label)) },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding).consumeWindowInsets(padding)
        when (Destination.entries[selected]) {
            Destination.Topology -> TopologyScreen(engState, vpnState, apkPath, modifier)
            Destination.Capabilities -> CapabilitiesScreen(capabilities, engConnected, modifier)
            Destination.Vpn -> {
                val vpn: VpnViewModel = viewModel()
                VpnScreen(
                    viewModel = vpn,
                    vpnState = vpnState,
                    engConnected = engConnected,
                    onDashboard = onDashboard,
                    onProfile = {
                        vpn.openProfile()
                        onProfile()
                    },
                    modifier = modifier,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TekitTopBar(state: EngState) {
    val connected = state.connection is Connection.Connected
    val mode = state.topology?.mode
    val label = when {
        !connected -> stringResource(R.string.eng_disconnected)
        mode == null -> stringResource(R.string.eng_connected)
        else -> stringResource(R.string.eng_connected_mode, stringResource(mode.labelRes()))
    }
    val colors = MaterialTheme.colorScheme
    TopAppBar(
        title = { Text(stringResource(R.string.app_name)) },
        actions = {
            StatusChip(
                label = label,
                containerColor = if (connected) colors.primaryContainer else colors.surfaceVariant,
                contentColor = if (connected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                modifier = Modifier.padding(end = 16.dp),
            )
        },
    )
}
