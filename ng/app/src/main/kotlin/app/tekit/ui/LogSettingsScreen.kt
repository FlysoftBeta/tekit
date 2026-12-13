package app.tekit.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.tekit.R
import app.tekit.logs.LogPreset
import app.tekit.state.AppConfig
import app.tekit.state.LogCollectConfig

/** The post-trigger window choices, in seconds; 0 saves only the snapshot. */
private val POST_TRIGGER_SECONDS = listOf(0, 30, 120, 300)
private val RETENTION_DAYS = listOf(1, 3, 7, 30)

/** What makes the collector save an entry, and how much of it is kept. */
@Composable
internal fun LogSettingsScreen(
    config: LogCollectConfig,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    val context = LocalContext.current
    var dialog by remember { mutableStateOf<LogDialog?>(null) }
    fun update(block: (LogCollectConfig) -> LogCollectConfig) {
        onUpdateConfig { it.copy(logCollect = block(it.logCollect)) }
    }
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.log_save_retention)) {
                LinkItem(
                    title = stringResource(R.string.log_post_trigger),
                    summary = stringResource(R.string.log_post_trigger_summary),
                    icon = TekitIcons.Timer,
                    onClick = { dialog = LogDialog.POST_TRIGGER },
                    value = { ValueText(postTriggerLabel(context, config.postTriggerSeconds)) },
                )
                LinkItem(
                    title = stringResource(R.string.log_retention),
                    summary = stringResource(R.string.log_retention_summary),
                    icon = TekitIcons.History,
                    onClick = { dialog = LogDialog.RETENTION },
                    value = { ValueText(stringResource(R.string.log_days, config.retentionDays)) },
                )
            }
        },
    ) {
        SettingsSection(stringResource(R.string.log_triggers)) {
            SwitchItem(
                title = stringResource(R.string.log_boot_trigger),
                summary = stringResource(R.string.log_boot_trigger_summary),
                icon = TekitIcons.Power,
                checked = config.bootTrigger,
                onCheckedChange = { enabled -> update { it.copy(bootTrigger = enabled) } },
            )
            LinkItem(
                title = stringResource(R.string.log_keywords),
                summary = if (config.keywords.isEmpty()) {
                    stringResource(R.string.log_keywords_none)
                } else {
                    config.keywords.joinToString(stringResource(R.string.log_keywords_separator))
                },
                icon = TekitIcons.Keyword,
                onClick = { dialog = LogDialog.KEYWORDS },
            )
        }
        SettingsSection(stringResource(R.string.log_presets)) {
            LogPreset.entries.forEach { preset ->
                val checked = preset.name in config.presets
                SettingsItem(
                    title = logPresetLabel(context, preset),
                    modifier = Modifier.toggleable(
                        value = checked,
                        role = Role.Checkbox,
                        onValueChange = { enabled ->
                            update {
                                val others = it.presets.filterNot { name -> name == preset.name }
                                it.copy(presets = if (enabled) others + preset.name else others)
                            }
                        },
                    ),
                    trailing = { Checkbox(checked = checked, onCheckedChange = null) },
                )
            }
        }
    }
    when (dialog) {
        LogDialog.KEYWORDS -> KeywordsDialog(config, onUpdateConfig, onDismiss = { dialog = null })
        LogDialog.POST_TRIGGER -> ChoiceDialog(
            title = stringResource(R.string.log_post_trigger),
            options = POST_TRIGGER_SECONDS.map { it to postTriggerLabel(context, it) },
            selected = config.postTriggerSeconds,
            onSelect = { seconds ->
                update { it.copy(postTriggerSeconds = seconds) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.RETENTION -> ChoiceDialog(
            title = stringResource(R.string.log_retention),
            options = RETENTION_DAYS.map { it to context.getString(R.string.log_days, it) },
            selected = config.retentionDays,
            onSelect = { days ->
                update { it.copy(retentionDays = days) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
}

private enum class LogDialog { KEYWORDS, POST_TRIGGER, RETENTION }

@Composable
private fun KeywordsDialog(
    config: LogCollectConfig,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf("") }
    fun add() {
        val keyword = value.trim()
        if (keyword.isEmpty()) return
        onUpdateConfig { current ->
            val keywords = current.logCollect.keywords
            current.copy(
                logCollect = current.logCollect.copy(
                    keywords = if (keyword in keywords) keywords else keywords + keyword,
                ),
            )
        }
        value = ""
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.log_keywords)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(R.string.log_keywords_dialog_hint),
                    style = MaterialTheme.typography.bodyMedium,
                )
                config.keywords.forEach { keyword ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(keyword, modifier = Modifier.weight(1f).padding(start = Spacing.XSmall))
                        TextButton(
                            onClick = {
                                onUpdateConfig { current ->
                                    current.copy(
                                        logCollect = current.logCollect.copy(
                                            keywords = current.logCollect.keywords.filterNot {
                                                it == keyword
                                            },
                                        ),
                                    )
                                }
                            },
                        ) {
                            Text(
                                stringResource(R.string.log_keyword_remove),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.fillMaxWidth().padding(top = Spacing.Small),
                    label = { Text(stringResource(R.string.log_keyword_add_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = ::add, enabled = value.isNotBlank()) {
                Text(stringResource(R.string.log_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.log_done)) }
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

private fun postTriggerLabel(context: Context, seconds: Int): String =
    when {
        seconds == 0 -> context.getString(R.string.log_post_snapshot)
        seconds % 60 == 0 -> context.getString(R.string.log_minutes, seconds / 60)
        else -> context.getString(R.string.log_seconds, seconds)
    }
