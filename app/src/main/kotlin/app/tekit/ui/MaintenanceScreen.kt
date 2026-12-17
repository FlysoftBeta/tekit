package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.state.AiKeyConfig
import app.tekit.state.AppConfig

/** tekit itself: its services, diagnostics, updates and removal. */
@Composable
internal fun MaintenanceScreen(
    snapshot: ProductRuntime.Snapshot,
    issue: StatusIssue?,
    logs: ProductRuntime.LogsState,
    busy: Boolean,
    onOpenStatus: () -> Unit,
    onOpenLogs: () -> Unit,
    onPickUpdate: () -> Unit,
    onRemoveCompanion: () -> Unit,
    onDeleteManagedProfile: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    val context = LocalContext.current
    val connected = snapshot.daemonConnected
    var pendingRemoval by remember { mutableStateOf<RemovalAction?>(null) }
    var editingAiKey by remember { mutableStateOf(false) }
    val aiKey = snapshot.state.config.aiKey
    PageContent(
        header = { DaemonNotice(connected, onOpenStatus) },
        secondary = {
            SettingsSection(stringResource(R.string.maintenance_update)) {
                SettingsItem(
                    title = stringResource(R.string.maintenance_version),
                    icon = TekitIcons.Info,
                    trailing = { ValueText(remember(context) { appVersion(context) }) },
                )
                LinkItem(
                    title = stringResource(R.string.maintenance_update_pick),
                    summary = stringResource(R.string.maintenance_update_hint),
                    icon = TekitIcons.Update,
                    enabled = connected && !busy,
                    onClick = onPickUpdate,
                )
                SectionRow { Hint(updateSummary(context, snapshot)) }
            }
            SettingsSection(stringResource(R.string.maintenance_remove)) {
                RemovalAction.entries.forEach { action ->
                    LinkItem(
                        title = action.title,
                        summary = action.summary,
                        icon = TekitIcons.Delete,
                        destructive = true,
                        enabled = action.available(connected, busy),
                        onClick = { pendingRemoval = action },
                    )
                }
            }
        },
    ) {
        SettingsSection(stringResource(R.string.maintenance_diagnostics)) {
            StatusLink(issue, onOpenStatus)
            LinkItem(
                title = stringResource(R.string.logs_title),
                summary = stringResource(R.string.logs_summary),
                icon = TekitIcons.Logs,
                onClick = onOpenLogs,
                value = {
                    ValueText(logStateLabel(context, snapshot.state.config.logCollect, logs.collecting))
                },
            )
            LinkItem(
                title = stringResource(R.string.maintenance_ai_key_thresholds),
                summary = stringResource(R.string.maintenance_ai_key_thresholds_summary),
                icon = TekitIcons.Sliders,
                onClick = { editingAiKey = true },
                value = {
                    ValueText(
                        stringResource(
                            R.string.maintenance_ai_key_thresholds_value,
                            aiKey.ignoreSeconds,
                            aiKey.unlockMinSeconds,
                            aiKey.unlockMaxSeconds,
                        ),
                    )
                },
            )
            SwitchItem(
                title = stringResource(R.string.maintenance_ai_key_toast),
                summary = stringResource(R.string.maintenance_ai_key_toast_summary),
                icon = TekitIcons.Info,
                checked = snapshot.state.config.aiKeyToast,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(aiKeyToast = checked) } },
            )
        }
    }
    if (editingAiKey) {
        AiKeyThresholdsDialog(
            config = aiKey,
            onConfirm = { next ->
                editingAiKey = false
                onUpdateConfig { it.copy(aiKey = next) }
            },
            onDismiss = { editingAiKey = false },
        )
    }
    pendingRemoval?.let { action ->
        RemovalDialog(
            action = action,
            busy = busy,
            onConfirm = {
                when (action) {
                    RemovalAction.REMOVE_COMPANION -> onRemoveCompanion()
                    RemovalAction.DELETE_MANAGED_PROFILE -> onDeleteManagedProfile()
                }
            },
            onDismiss = { pendingRemoval = null },
        )
    }
}

/** Edits the three hold-length thresholds in seconds. */
@Composable
private fun AiKeyThresholdsDialog(
    config: AiKeyConfig,
    onConfirm: (AiKeyConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var ignore by remember(config) { mutableStateOf(config.ignoreSeconds.toString()) }
    var min by remember(config) { mutableStateOf(config.unlockMinSeconds.toString()) }
    var max by remember(config) { mutableStateOf(config.unlockMaxSeconds.toString()) }
    val ignoreValue = ignore.trim().toIntOrNull()
    val minValue = min.trim().toIntOrNull()
    val maxValue = max.trim().toIntOrNull()
    val threshold = if (
        ignoreValue != null && minValue != null && maxValue != null &&
            ignoreValue >= 0 && minValue >= 0 && maxValue >= 0 &&
            ignoreValue <= minValue && minValue < maxValue
    ) {
        AiKeyConfig(ignoreValue, minValue, maxValue)
    } else {
        null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.maintenance_ai_key_thresholds)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AiKeyThresholdField(
                    label = stringResource(R.string.maintenance_ai_key_ignore_seconds),
                    value = ignore,
                    onValueChange = { ignore = it },
                )
                AiKeyThresholdField(
                    label = stringResource(R.string.maintenance_ai_key_unlock_min_seconds),
                    value = min,
                    onValueChange = { min = it },
                )
                AiKeyThresholdField(
                    label = stringResource(R.string.maintenance_ai_key_unlock_max_seconds),
                    value = max,
                    onValueChange = { max = it },
                )
                Hint(stringResource(R.string.maintenance_ai_key_thresholds_hint))
                if (threshold == null) {
                    Text(
                        text = stringResource(R.string.maintenance_ai_key_thresholds_invalid),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { threshold?.let(onConfirm) },
                enabled = threshold != null,
            ) {
                Text(stringResource(R.string.config_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun AiKeyThresholdField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { next -> onValueChange(next.filter { it.isDigit() }) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
