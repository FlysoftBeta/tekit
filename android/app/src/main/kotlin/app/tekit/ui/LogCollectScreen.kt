package app.tekit.ui

import android.content.Context
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.R
import app.tekit.protocol.LogCollectConfig
import app.tekit.protocol.LogItem
import app.tekit.protocol.LogKeywordPreset
import app.tekit.protocol.LogKind
import app.tekit.protocol.LogTriggerReason
import app.tekit.state.ActionState
import app.tekit.state.ConfigViewModel
import app.tekit.state.LogCollectViewModel
import app.tekit.state.LogViewerState
import app.tekit.state.SystemdConnection
import app.tekit.state.connected
import java.text.DateFormat
import java.util.Date

/** The choices of the post-trigger window, in seconds; 0 saves the snapshot only. */
private val POST_TRIGGER_SECONDS = listOf(0, 30, 120, 300)
private val RETENTION_DAYS = listOf(1, 3, 7, 30)

/**
 * The log collector's settings (`AppConfig.logCollect`, edited through [ConfigViewModel]; they do
 * not need the daemon) and, while the daemon is connected, the saved items. teksystemd owns the
 * items; this page only lists, opens and deletes them.
 */
@Composable
internal fun LogCollectScreen(config: ConfigViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val logs: LogCollectViewModel = viewModel()
    val settings by config.state.collectAsStateWithLifecycle()
    val state by logs.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
    val viewer = state.viewer
    LaunchedEffect(connection.connected) {
        if (connection.connected) logs.refresh()
    }
    BackHandler { if (viewer != null) logs.closeViewer() else onBack() }
    if (viewer != null) {
        LogViewer(viewer, logs, modifier)
        return
    }
    val log = settings.logCollect
    val context = LocalContext.current
    var dialog by remember { mutableStateOf<LogDialog?>(null) }
    when (dialog) {
        LogDialog.KEYWORDS -> KeywordsDialog(log = log, config = config, onDismiss = { dialog = null })
        LogDialog.POST_TRIGGER -> ChoiceDialog(
            title = R.string.log_collect_post,
            options = POST_TRIGGER_SECONDS.map { it to postTriggerLabel(context, it) },
            selected = log.postTriggerSeconds,
            onSelect = {
                config.setLogPostTriggerSeconds(it)
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.RETENTION -> ChoiceDialog(
            title = R.string.log_collect_retention,
            options = RETENTION_DAYS.map { it to context.getString(R.string.log_collect_days, it) },
            selected = log.retentionDays,
            onSelect = {
                config.setLogRetentionDays(it)
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.CLEAR -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.log_clear_title)) },
            text = { Text(stringResource(R.string.log_clear_text)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        logs.clear()
                        dialog = null
                    },
                ) { Text(stringResource(R.string.log_clear_action)) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
        )
        null -> Unit
    }
    val busy = state.action == ActionState.Running
    Scaffold(
        modifier = modifier,
        topBar = {
            DetailTopBar(
                title = R.string.log_collect,
                onBack = onBack,
                action = {
                    if (connection.connected) {
                        IconButton(onClick = logs::refresh) {
                            Icon(painterResource(R.drawable.ic_refresh), contentDescription = stringResource(R.string.log_refresh))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            SettingsPage {
                ActionFeedback(settings.action, Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
                ActionFeedback(state.action, Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
                SettingsSection(stringResource(R.string.log_section_options)) {
                    switchItem(
                        title = context.getString(R.string.log_collect_enabled),
                        summary = context.getString(R.string.log_collect_enabled_summary),
                        checked = log.enabled,
                        onCheckedChange = config::setLogEnabled,
                    )
                    if (log.enabled && connection.connected) {
                        item(
                            title = context.getString(R.string.log_collect_now),
                            summary = context.getString(R.string.log_collect_now_summary),
                            onClick = if (busy) null else logs::triggerNow,
                        )
                    }
                }
                if (log.enabled) {
                    SettingsSection(stringResource(R.string.log_section_triggers)) {
                        switchItem(
                            title = context.getString(R.string.log_collect_boot),
                            summary = context.getString(R.string.log_collect_boot_summary),
                            checked = log.bootTrigger,
                            onCheckedChange = config::setLogBootTrigger,
                        )
                        item(
                            title = context.getString(R.string.log_collect_keywords),
                            summary = keywordsSummary(context, log),
                            onClick = { dialog = LogDialog.KEYWORDS },
                        )
                        item(
                            title = context.getString(R.string.log_collect_post),
                            summary = context.getString(R.string.log_collect_post_summary),
                            onClick = { dialog = LogDialog.POST_TRIGGER },
                            trailing = { Text(postTriggerLabel(context, log.postTriggerSeconds)) },
                        )
                    }
                }
                SettingsSection(stringResource(R.string.log_items)) {
                    item(
                        title = context.getString(R.string.log_collect_retention),
                        onClick = { dialog = LogDialog.RETENTION },
                        trailing = { Text(context.getString(R.string.log_collect_days, log.retentionDays)) },
                    )
                    if (connection.connected) {
                        item(
                            title = context.getString(R.string.log_clear),
                            onClick = if (busy || state.items.isNullOrEmpty()) null else ({ dialog = LogDialog.CLEAR }),
                        )
                        for (logItem in state.items.orEmpty()) {
                            item(
                                title = DateFormat.getDateTimeInstance().format(Date(logItem.triggeredAt)),
                                supporting = { Text(itemSummary(context, logItem)) },
                                onClick = { logs.open(logItem, LogKind.LOGCAT) },
                                trailing = {
                                    IconButton(onClick = { logs.delete(logItem) }) {
                                        Icon(
                                            painterResource(R.drawable.ic_delete),
                                            contentDescription = stringResource(R.string.log_delete),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                if (connection.connected && state.items?.isEmpty() == true) {
                    Text(
                        text = stringResource(R.string.log_items_empty),
                        modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

private enum class LogDialog { KEYWORDS, POST_TRIGGER, RETENTION, CLEAR }

private val LogKeywordPreset.label: Int
    get() = when (this) {
        LogKeywordPreset.FORCE_STOP -> R.string.log_preset_force_stop
        LogKeywordPreset.CRASH -> R.string.log_preset_crash
        LogKeywordPreset.APP_START -> R.string.log_preset_app_start
        LogKeywordPreset.PACKAGE_CHANGE -> R.string.log_preset_package_change
    }

private fun keywordsSummary(context: Context, log: LogCollectConfig): String {
    val names = log.presets.map { context.getString(it.label) } + log.keywords
    return if (names.isEmpty()) context.getString(R.string.log_collect_keywords_none) else names.joinToString("、")
}

/**
 * The built-in triggers, which can only be turned on or off, and the user's own keywords. Every
 * change applies at once; the button only closes the dialog.
 */
@Composable
private fun KeywordsDialog(log: LogCollectConfig, config: ConfigViewModel, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf("") }
    fun add() {
        config.addLogKeyword(value)
        value = ""
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.log_collect_keywords)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(R.string.log_collect_keywords_summary),
                    style = MaterialTheme.typography.bodyMedium,
                )
                for (preset in LogKeywordPreset.entries) {
                    val checked = preset in log.presets
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checked,
                                role = Role.Checkbox,
                                onValueChange = { config.setLogPreset(preset, it) },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        Text(stringResource(preset.label))
                    }
                }
                for (keyword in log.keywords) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(keyword, modifier = Modifier.weight(1f).padding(start = 4.dp))
                        IconButton(onClick = { config.removeLogKeyword(keyword) }) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.log_collect_keyword_remove),
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { value = it },
                        modifier = Modifier.weight(1f),
                        label = { Text(stringResource(R.string.log_collect_keyword_hint)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (value.isNotBlank()) add() }),
                    )
                    IconButton(enabled = value.isNotBlank(), onClick = ::add) {
                        Icon(painterResource(R.drawable.ic_add), contentDescription = stringResource(R.string.log_collect_keyword_add))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_ok)) } },
    )
}

@Composable
private fun LogViewer(viewer: LogViewerState, logs: LogCollectViewModel, modifier: Modifier) {
    Scaffold(
        modifier = modifier,
        topBar = {
            DetailTopBar(
                title = R.string.log_collect,
                onBack = logs::closeViewer,
                action = {
                    IconButton(onClick = { logs.delete(viewer.item) }) {
                        Icon(painterResource(R.drawable.ic_delete), contentDescription = stringResource(R.string.log_delete))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (kind in LogKind.entries) {
                    FilterChip(
                        selected = viewer.kind == kind,
                        onClick = { if (viewer.kind != kind) logs.open(viewer.item, kind) },
                        label = { Text(stringResource(if (kind == LogKind.LOGCAT) R.string.log_kind_logcat else R.string.log_kind_dmesg)) },
                    )
                }
            }
            when (viewer) {
                is LogViewerState.Loading -> Placeholder(stringResource(R.string.log_view_loading))
                is LogViewerState.Failed -> ActionFeedback(ActionState.Failed(viewer.error), Modifier.padding(16.dp))
                is LogViewerState.Loaded -> if (viewer.lines.isEmpty()) {
                    Placeholder(stringResource(R.string.log_view_empty))
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (viewer.truncated) {
                            Text(
                                text = stringResource(R.string.log_view_truncated, LogCollectViewModel.MAX_LINES),
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        LazyColumn(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
                            items(viewer.lines) { line ->
                                Text(text = line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceDialog(
    title: Int,
    options: List<Pair<Int, String>>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column {
                for ((value, label) in options) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = value == selected, role = Role.RadioButton, onClick = { onSelect(value) })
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
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun postTriggerLabel(context: Context, seconds: Int): String = when {
    seconds == 0 -> context.getString(R.string.log_collect_post_off)
    seconds % 60 == 0 -> context.getString(R.string.log_collect_minutes, seconds / 60)
    else -> context.getString(R.string.log_collect_seconds, seconds)
}

private fun itemSummary(context: Context, item: LogItem): String {
    val reasons = item.reasons.joinToString("、") { reasonLabel(context, it) }
    val sizes = context.getString(
        R.string.log_item_sizes,
        Formatter.formatShortFileSize(context, item.logcatBytes),
        Formatter.formatShortFileSize(context, item.dmesgBytes),
    )
    val open = if (item.closedAt == null) "\n${context.getString(R.string.log_item_open)}" else ""
    return "$reasons\n$sizes$open"
}

/** `BOOT`, `MANUAL`, `KEYWORD:<keyword>` or `PRESET:<preset>` as teksystemd wrote it into the item. */
private fun reasonLabel(context: Context, reason: String): String {
    val keyword = "${LogTriggerReason.KEYWORD.name}:"
    val preset = "${LogTriggerReason.PRESET.name}:"
    return when {
        reason == LogTriggerReason.BOOT.name -> context.getString(R.string.log_reason_boot)
        reason == LogTriggerReason.MANUAL.name -> context.getString(R.string.log_reason_manual)
        reason.startsWith(keyword) -> context.getString(R.string.log_reason_keyword, reason.removePrefix(keyword))
        reason.startsWith(preset) -> LogKeywordPreset.entries
            .firstOrNull { it.name == reason.removePrefix(preset) }
            ?.let { context.getString(it.label) }
            ?: reason
        else -> reason
    }
}
