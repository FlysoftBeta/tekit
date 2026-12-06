package app.tekit

import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import app.tekit.ui.SettingsPage
import app.tekit.ui.SettingsSection

/** Device-level settings in system-settings style rows; rows that need the daemon hide without it. */
@Composable
internal fun SystemScreen(config: ConfigViewModel) {
    val state by config.state.collectAsStateWithLifecycle()
    val updates: UpdateViewModel = viewModel()
    val updateState by updates.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val appState by ProductRuntime.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val daemonConnected = connection.connected
    var showUpdatePicker by remember { mutableStateOf(false) }
    var showUninstall by remember { mutableStateOf(false) }
    if (showUpdatePicker) {
        FilePickerDialog(
            title = stringResource(R.string.system_update_pick),
            accept = UpdatePackage::isPackageFile,
            onDismiss = { showUpdatePicker = false },
            onPick = { file ->
                showUpdatePicker = false
                updates.install(file)
            },
        )
    }
    updateState.volumeRequest?.let { request ->
        // Keyed by volume so each request opens a fresh picker in the previous volume's folder.
        key(request.number) {
            FilePickerDialog(
                title = stringResource(R.string.update_volume_pick, request.number),
                accept = UpdatePackage::isPackageFile,
                onDismiss = { updates.provideVolume(null) },
                onPick = updates::provideVolume,
                initialDirectory = request.directory,
            )
        }
    }
    if (showUninstall) UninstallDialog(onDismiss = { showUninstall = false })
    val updateSummary = updateSummary(updateState)
    val versionValue = stringResource(R.string.system_version_value, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
    val errorColor = MaterialTheme.colorScheme.error
    SettingsPage {
        ActionFeedback(state.action, Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
        SettingsSection(stringResource(R.string.system_advanced)) {
            switchItem(
                title = context.getString(R.string.system_usb),
                checked = state.usbDebugging,
                onCheckedChange = config::setUsbDebugging,
            )
            val baseline = appState?.displayBaseDensity
            if (daemonConnected && baseline != null) row { shapes -> DisplayRow(baseline, shapes) }
            item(
                title = context.getString(R.string.system_dock),
                onClick = { context.startActivity(Intent(context, AssistantActivity::class.java)) },
            )
        }
        SettingsSection(stringResource(R.string.system_activation)) {
            switchItem(
                title = context.getString(R.string.system_auto_activation),
                checked = state.autoActivation,
                onCheckedChange = config::setAutoActivation,
            )
        }
        SettingsSection(stringResource(R.string.system_update_and_uninstall)) {
            item(title = context.getString(R.string.system_version), summary = versionValue)
            if (daemonConnected) {
                item(
                    title = context.getString(R.string.system_update_pick),
                    summary = updateSummary,
                    onClick = if (updateState.running) null else ({ showUpdatePicker = true }),
                )
            }
            item(
                title = context.getString(R.string.system_uninstall),
                titleColor = errorColor,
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
