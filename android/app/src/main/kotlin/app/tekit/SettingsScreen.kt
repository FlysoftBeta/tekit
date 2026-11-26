package app.tekit

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import app.tekit.ui.DetailTopBar
import app.tekit.ui.SectionCard

@Composable
internal fun SettingsScreen(onBack: () -> Unit, onEnvironment: () -> Unit) {
    val settings: SettingsViewModel = viewModel()
    val state by settings.state.collectAsStateWithLifecycle()
    val updates: UpdateViewModel = viewModel()
    val updateState by updates.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val daemonConnected = connection.connection is Connection.Connected
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) updates.install(uri)
    }
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = { DetailTopBar(R.string.settings_title, onBack) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionCard(stringResource(R.string.settings_mocks_title)) {
                    Text(
                        text = stringResource(R.string.settings_mocks_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    for (option in MockOption.entries) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(option.label),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Switch(
                                checked = option.enabled(state.mocks),
                                onCheckedChange = { settings.setMock(option, it) },
                                enabled = !state.saving,
                            )
                        }
                    }
                }
            }
            item {
                SectionCard(stringResource(R.string.settings_update_title)) {
                    Text(
                        text = stringResource(R.string.settings_update_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = { picker.launch(arrayOf("*/*")) },
                        enabled = daemonConnected && !updateState.running,
                    ) {
                        Text(
                            stringResource(
                                if (updateState.running) {
                                    R.string.settings_update_running
                                } else {
                                    R.string.settings_update_pick
                                },
                            ),
                        )
                    }
                    if (!daemonConnected) {
                        Text(
                            text = stringResource(R.string.settings_update_daemon_required),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    updateState.status?.let { status ->
                        Text(
                            text = stringResource(status.phase.labelRes()),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        status.detail?.takeIf { it.isNotBlank() }?.let { detail ->
                            Text(detail, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (updateState.complete) {
                        Text(
                            text = stringResource(R.string.settings_update_restart),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    updateState.error?.let { error ->
                        Text(
                            text = error.message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            item {
                SectionCard(stringResource(R.string.settings_entries_title)) {
                    TextButton(onClick = onEnvironment) {
                        Text(stringResource(R.string.settings_entry_environment))
                    }
                    TextButton(
                        onClick = {
                            context.startActivity(Intent(context, AssistantActivity::class.java))
                        },
                    ) {
                        Text(stringResource(R.string.settings_entry_assistant))
                    }
                }
            }
            item { ActionFeedback(state.action) }
        }
    }
}
