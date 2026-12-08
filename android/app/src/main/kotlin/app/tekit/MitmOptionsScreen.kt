package app.tekit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.protocol.MockEndpoint
import app.tekit.protocol.MockKind
import app.tekit.ui.ActionFeedback
import app.tekit.ui.DetailTopBar
import app.tekit.ui.SettingsPage
import app.tekit.ui.SettingsSection

/** One switch per intercepted endpoint; a switched-off endpoint goes straight to the server. */
@Composable
internal fun MitmOptionsScreen(config: ConfigViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val state by config.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    BackHandler(onBack = onBack)
    Scaffold(
        modifier = modifier,
        topBar = { DetailTopBar(title = R.string.mitm_options, onBack = onBack) },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            SettingsPage {
                ActionFeedback(state.action, Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
                SettingsSection(stringResource(R.string.mitm_endpoints)) {
                    for (endpoint in MockEndpoint.entries) {
                        switchItem(
                            title = endpoint.path,
                            summary = context.getString(
                                R.string.mitm_endpoint_summary,
                                endpoint.host,
                                context.getString(endpoint.kind.label()),
                            ),
                            checked = endpoint.enabled(state.mocks),
                            onCheckedChange = { config.setMock(endpoint, it) },
                        )
                    }
                }
            }
        }
    }
}

private fun MockKind.label(): Int = when (this) {
    MockKind.MOCK -> R.string.mitm_kind_mock
    MockKind.REJECT -> R.string.mitm_kind_reject
    MockKind.HIDE_APPS -> R.string.mitm_kind_hide_apps
}
