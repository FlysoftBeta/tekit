package app.tekit

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import app.tekit.ui.DaemonRequired
import app.tekit.ui.Hint
import app.tekit.ui.SectionCard

/** Device-level controls teksystemd carries out: USB debugging, display size, self-update, the dock. */
@Composable
internal fun SystemScreen(config: ConfigViewModel) {
    val state by config.state.collectAsStateWithLifecycle()
    val updates: UpdateViewModel = viewModel()
    val updateState by updates.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val daemonConnected = connection.connected
    var showUpdatePicker by remember { mutableStateOf(false) }
    if (showUpdatePicker) {
        FilePickerDialog(
            title = stringResource(R.string.system_update_pick),
            extensions = setOf(".tar.zst"),
            onDismiss = { showUpdatePicker = false },
            onPick = { file ->
                showUpdatePicker = false
                updates.install(file)
            },
        )
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(stringResource(R.string.system_usb_title)) {
                Hint(stringResource(R.string.system_usb_hint))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.system_usb_label),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(checked = state.usbDebugging, onCheckedChange = config::setUsbDebugging)
                }
                ActionFeedback(state.action)
            }
        }
        item { DisplaySection(daemonConnected) }
        item {
            SectionCard(stringResource(R.string.system_update_title)) {
                Hint(stringResource(R.string.system_update_hint, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
                Button(
                    onClick = { showUpdatePicker = true },
                    enabled = daemonConnected && !updateState.running,
                ) {
                    Text(
                        stringResource(
                            if (updateState.running) R.string.system_update_running else R.string.system_update_pick,
                        ),
                    )
                }
                if (!daemonConnected) DaemonRequired()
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
            SectionCard(stringResource(R.string.system_dock_title)) {
                Hint(stringResource(R.string.system_dock_hint))
                OutlinedButton(
                    onClick = { context.startActivity(Intent(context, AssistantActivity::class.java)) },
                ) {
                    Text(stringResource(R.string.system_dock_open))
                }
            }
        }
    }
}
