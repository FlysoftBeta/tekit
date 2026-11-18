package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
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
}

@Composable
private fun TekitApp(apkPath: String, capabilities: CapabilitiesViewModel = viewModel()) {
    val engState by EngConnection.state.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableIntStateOf(Destination.Topology.ordinal) }
    Scaffold(
        topBar = { TekitTopBar(engState) },
        bottomBar = {
            NavigationBar {
                for (destination in Destination.entries) {
                    NavigationBarItem(
                        selected = selected == destination.ordinal,
                        onClick = { selected = destination.ordinal },
                        icon = { Icon(painterResource(destination.icon), contentDescription = null) },
                        label = { Text(stringResource(destination.label)) },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding).consumeWindowInsets(padding)
        when (Destination.entries[selected]) {
            Destination.Topology -> TopologyScreen(engState, apkPath, modifier)
            Destination.Capabilities -> CapabilitiesScreen(
                capabilities,
                engState.connection is Connection.Connected,
                modifier,
            )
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
