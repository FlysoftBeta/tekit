package app.tekit

import android.content.Intent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import app.tekit.ui.SettingsRow
import app.tekit.ui.SettingsSection

/** Device-level settings in system-settings style rows; rows that need the daemon hide without it. */
@Composable
internal fun SystemScreen(config: ConfigViewModel) {
    val state by config.state.collectAsStateWithLifecycle()
    val updates: UpdateViewModel = viewModel()
    val updateState by updates.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val daemonConnected = connection.connected
    var showUpdatePicker by remember { mutableStateOf(false) }
    var showUninstall by remember { mutableStateOf(false) }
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
    if (showUninstall) UninstallDialog(onDismiss = { showUninstall = false })
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ActionFeedback(state.action, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        SettingsSection(stringResource(R.string.system_advanced)) {
            SettingsRow(
                title = stringResource(R.string.system_usb),
                onClick = { config.setUsbDebugging(!state.usbDebugging) },
                trailing = { Switch(checked = state.usbDebugging, onCheckedChange = config::setUsbDebugging) },
            )
            if (daemonConnected) DisplayRow()
            SettingsRow(
                title = stringResource(R.string.system_dock),
                onClick = { context.startActivity(Intent(context, AssistantActivity::class.java)) },
            )
        }
        SettingsSection(stringResource(R.string.system_activation)) {
            SettingsRow(
                title = stringResource(R.string.system_auto_activation),
                onClick = { config.setAutoActivation(!state.autoActivation) },
                trailing = { Checkbox(checked = state.autoActivation, onCheckedChange = config::setAutoActivation) },
            )
        }
        SettingsSection(stringResource(R.string.system_update_and_uninstall)) {
            SettingsRow(
                title = stringResource(R.string.system_version),
                summary = stringResource(R.string.system_version_value, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
            )
            if (daemonConnected) {
                SettingsRow(
                    title = stringResource(R.string.system_update_pick),
                    summary = updateSummary(updateState),
                    onClick = if (updateState.running) null else ({ showUpdatePicker = true }),
                )
            }
            SettingsRow(
                title = stringResource(R.string.system_uninstall),
                titleColor = MaterialTheme.colorScheme.error,
                onClick = { showUninstall = true },
            )
        }
    }
}

@Composable
private fun updateSummary(state: UpdateUiState): String? {
    state.error?.let { return it.message }
    val status = state.status ?: return null
    val phase = stringResource(status.phase.labelRes())
    val detail = status.detail?.takeIf { it.isNotBlank() }
    return if (detail == null) phase else "$phase · $detail"
}
