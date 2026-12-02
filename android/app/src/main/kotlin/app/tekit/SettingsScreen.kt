package app.tekit

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import app.tekit.ui.SectionCard

@Composable
internal fun SettingsScreen(onEnvironment: () -> Unit) {
    val settings: SettingsViewModel = viewModel()
    val state by settings.state.collectAsStateWithLifecycle()
    val updates: UpdateViewModel = viewModel()
    val updateState by updates.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val daemonConnected = connection.connection is Connection.Connected
    var showUpdatePicker by remember { mutableStateOf(false) }
    if (showUpdatePicker) {
        FilePickerDialog(
            title = stringResource(R.string.settings_update_pick),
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
            SectionCard(stringResource(R.string.settings_catalogs_title)) {
                Text(
                    text = stringResource(R.string.settings_catalogs_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.catalogs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_catalogs_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                state.catalogs.forEachIndexed { index, catalog ->
                    val invalid = catalog.isNotBlank() && !isServerRoot(catalog.trim())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = catalog,
                            onValueChange = { settings.updateCatalog(index, it) },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text(stringResource(R.string.settings_catalog_placeholder)) },
                            singleLine = true,
                            isError = invalid,
                            supportingText = if (invalid) {
                                { Text(stringResource(R.string.settings_catalog_invalid)) }
                            } else {
                                null
                            },
                        )
                        IconButton(onClick = { settings.removeCatalog(index) }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.settings_catalog_remove),
                            )
                        }
                    }
                }
                TextButton(onClick = settings::addCatalog) {
                    Text(stringResource(R.string.settings_catalogs_add))
                }
            }
        }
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
                        )
                    }
                }
            }
        }
        item {
            SectionCard(stringResource(R.string.settings_usb_title)) {
                Text(
                    text = stringResource(R.string.settings_usb_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.settings_usb_label),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(
                        checked = state.usbDebugging,
                        onCheckedChange = settings::setUsbDebugging,
                    )
                }
            }
        }
        item { DisplaySection(daemonConnected) }
        item {
            SectionCard(stringResource(R.string.settings_update_title)) {
                Text(
                    text = stringResource(R.string.settings_update_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(
                    onClick = { showUpdatePicker = true },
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
