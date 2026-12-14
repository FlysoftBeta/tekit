package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.tekit.R
import app.tekit.logs.LogPreset
import app.tekit.logs.LogReason
import app.tekit.logs.LogTriggerKey
import app.tekit.logs.windowOf
import app.tekit.state.AppConfig
import app.tekit.state.LogCollectConfig
import app.tekit.state.LogWindow

private val BUFFER_MEGABYTES = listOf(16, 64, 128, 256)

/** The offered lookbacks; null is the whole system buffer. */
private val LINES_BEFORE = listOf(100, 300, 1_000, 3_000, LogWindow.MAX_BEFORE, null)
private val LINES_AFTER = listOf(100, 200, 300, 500, 1_000)

private sealed interface LogDialog {
    data object BufferSize : LogDialog

    data object Clear : LogDialog

    data object AddKeyword : LogDialog

    data class Window(val title: String, val key: LogTriggerKey) : LogDialog
}

/** Whether logs are collected, what triggers an event and how many lines around it are kept. */
@Composable
internal fun LogSettingsScreen(
    config: LogCollectConfig,
    collecting: Boolean,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onClear: () -> Unit,
) {
    val context = LocalContext.current
    var dialog by remember { mutableStateOf<LogDialog?>(null) }
    fun update(block: (LogCollectConfig) -> LogCollectConfig) {
        onUpdateConfig { it.copy(logCollect = block(it.logCollect)) }
    }

    @Composable
    fun TriggerItem(title: String, key: LogTriggerKey, icon: ImageVector?, trailing: (@Composable () -> Unit)?) {
        SettingsItem(
            title = title,
            summary = windowLabel(config.windowOf(key)),
            icon = icon,
            onClick = { dialog = LogDialog.Window(title, key) },
            trailing = trailing,
        )
    }

    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.log_keywords)) {
                SectionRow { Hint(stringResource(R.string.log_keywords_dialog_hint)) }
                config.keywords.forEach { keyword ->
                    val key = LogTriggerKey(LogReason.KEYWORD, keyword)
                    TriggerItem(keyword, key, icon = null) {
                        IconButton(
                            onClick = {
                                update {
                                    it.copy(keywords = it.keywords - keyword, windows = it.windows - key.configName)
                                }
                            },
                        ) {
                            Icon(TekitIcons.Delete, stringResource(R.string.log_keyword_remove))
                        }
                    }
                }
                LinkItem(
                    title = stringResource(R.string.log_keyword_add_hint),
                    icon = TekitIcons.Keyword,
                    onClick = { dialog = LogDialog.AddKeyword },
                )
            }
            SettingsSection(stringResource(R.string.log_storage)) {
                LinkItem(
                    title = stringResource(R.string.log_buffer_size),
                    summary = stringResource(R.string.log_buffer_size_summary),
                    icon = TekitIcons.History,
                    onClick = { dialog = LogDialog.BufferSize },
                    value = { ValueText(stringResource(R.string.log_megabytes, config.bufferMegabytes)) },
                )
                LinkItem(
                    title = stringResource(R.string.logs_clear),
                    icon = TekitIcons.Delete,
                    destructive = true,
                    onClick = { dialog = LogDialog.Clear },
                )
            }
        },
    ) {
        SettingsSection(stringResource(R.string.logs_collect)) {
            SwitchItem(
                title = stringResource(R.string.logs_enable),
                summary = logStateLabel(context, config, collecting),
                icon = TekitIcons.Logs,
                checked = config.enabled,
                onCheckedChange = { enabled -> update { it.copy(enabled = enabled) } },
            )
        }
        SettingsSection(stringResource(R.string.log_triggers)) {
            SectionRow { Hint(stringResource(R.string.log_triggers_hint)) }
            TriggerItem(
                title = stringResource(R.string.log_reason_manual),
                key = LogTriggerKey(LogReason.MANUAL, null),
                icon = TekitIcons.Save,
                trailing = null,
            )
            TriggerItem(
                title = stringResource(R.string.log_reason_boot),
                key = LogTriggerKey(LogReason.BOOT, null),
                icon = TekitIcons.Power,
            ) {
                Switch(
                    checked = config.bootTrigger,
                    onCheckedChange = { enabled -> update { it.copy(bootTrigger = enabled) } },
                )
            }
            LogPreset.entries.forEach { preset ->
                TriggerItem(
                    title = logPresetLabel(context, preset),
                    key = LogTriggerKey(LogReason.PRESET, preset.name),
                    icon = TekitIcons.Bolt,
                ) {
                    Switch(
                        checked = preset.name in config.presets,
                        onCheckedChange = { enabled ->
                            update {
                                val others = it.presets - preset.name
                                it.copy(presets = if (enabled) others + preset.name else others)
                            }
                        },
                    )
                }
            }
        }
    }
    when (val open = dialog) {
        LogDialog.AddKeyword -> KeywordDialog(
            onAdd = { keyword ->
                update { if (keyword in it.keywords) it else it.copy(keywords = it.keywords + keyword) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.BufferSize -> ChoiceDialog(
            title = stringResource(R.string.log_buffer_size),
            options = BUFFER_MEGABYTES.map { it to stringResource(R.string.log_megabytes, it) },
            selected = config.bufferMegabytes,
            onSelect = { megabytes ->
                update { it.copy(bufferMegabytes = megabytes) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.Clear -> ConfirmDialog(
            title = stringResource(R.string.logs_clear_title),
            text = stringResource(R.string.logs_clear_text),
            confirmLabel = stringResource(R.string.logs_clear_action),
            destructive = true,
            onConfirm = {
                dialog = null
                onClear()
            },
            onDismiss = { dialog = null },
        )
        is LogDialog.Window -> WindowDialog(
            title = open.title,
            window = config.windowOf(open.key),
            onChange = { window -> update { it.copy(windows = it.windows + (open.key.configName to window)) } },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
}

@Composable
private fun windowLabel(window: LogWindow): String {
    val before = window.before?.let { stringResource(R.string.log_lines_before, it) }
        ?: stringResource(R.string.log_buffer_before)
    return before + " · " + stringResource(R.string.log_lines_after, window.after)
}

@Composable
private fun WindowDialog(
    title: String,
    window: LogWindow,
    onChange: (LogWindow) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.Small),
            ) {
                Text(stringResource(R.string.log_window_before), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
                    LINES_BEFORE.forEach { lines ->
                        FilterChip(
                            selected = window.before == lines,
                            onClick = { onChange(window.copy(before = lines)) },
                            label = { Text(lines?.toString() ?: stringResource(R.string.log_whole_buffer)) },
                        )
                    }
                }
                Hint(stringResource(R.string.log_whole_buffer_hint))
                Text(stringResource(R.string.log_window_after), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
                    LINES_AFTER.forEach { lines ->
                        FilterChip(
                            selected = window.after == lines,
                            onClick = { onChange(window.copy(after = lines)) },
                            label = { Text(lines.toString()) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.log_done)) }
        },
    )
}

@Composable
private fun KeywordDialog(onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf("") }
    val keyword = value.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.log_keyword_add_hint)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (keyword.isNotEmpty()) onAdd(keyword) }),
            )
        },
        confirmButton = {
            TextButton(onClick = { onAdd(keyword) }, enabled = keyword.isNotEmpty()) {
                Text(stringResource(R.string.log_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun ChoiceDialog(
    title: String,
    options: List<Pair<Int, String>>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = value == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(value) },
                            )
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = value == selected, onClick = null)
                        Text(label)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
