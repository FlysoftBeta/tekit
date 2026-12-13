package app.tekit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.logs.LogItem
import app.tekit.logs.LogKind
import app.tekit.logs.LogPreset
import app.tekit.logs.LogReason
import app.tekit.logs.LogText
import app.tekit.state.AppConfig
import app.tekit.state.LogCollectConfig
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException

/** The post-trigger window choices, in seconds; 0 saves only the snapshot. */
private val POST_TRIGGER_SECONDS = listOf(0, 30, 120, 300)
private val RETENTION_DAYS = listOf(1, 3, 7, 30)

/**
 * The App-owned log collection: settings, the saved item list and one item's log files.
 *
 * The screen only edits `AppConfig.logCollect` and calls the runtime callbacks; the collector and
 * the files live in [ProductRuntime]. An item opens in place, so the App's four-tab navigation is
 * untouched.
 */
@Composable
internal fun LogCollectScreen(
    config: LogCollectConfig,
    logs: ProductRuntime.LogsState,
    onBack: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onCaptureNow: () -> Unit,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onDelete: (String) -> Unit,
    loadLog: suspend (LogItem, LogKind) -> LogText,
) {
    val context = LocalContext.current
    var viewer by remember { mutableStateOf<LogItem?>(null) }
    var viewerKind by remember { mutableStateOf(LogKind.LOGCAT) }
    var dialog by remember { mutableStateOf<LogDialog?>(null) }
    var deleteTarget by remember { mutableStateOf<LogItem?>(null) }
    LaunchedEffect(Unit) { onRefresh() }
    BackHandler { if (viewer != null) viewer = null else onBack() }
    viewer?.let { item ->
        LogItemDetail(
            item = item,
            kind = viewerKind,
            onKind = { viewerKind = it },
            onBack = { viewer = null },
            onDelete = { deleteTarget = item },
            loadLog = loadLog,
        )
        DeleteDialog(deleteTarget, onClear = { deleteTarget = null }, onDelete = onDelete)
        return
    }
    when (dialog) {
        LogDialog.KEYWORDS -> KeywordsDialog(config, onUpdateConfig, onDismiss = { dialog = null })
        LogDialog.POST_TRIGGER -> ChoiceDialog(
            title = stringResource(R.string.log_post_trigger),
            options = POST_TRIGGER_SECONDS.map { it to postTriggerLabel(context, it) },
            selected = config.postTriggerSeconds,
            onSelect = { seconds ->
                onUpdateConfig { it.copy(logCollect = it.logCollect.copy(postTriggerSeconds = seconds)) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.RETENTION -> ChoiceDialog(
            title = stringResource(R.string.log_retention),
            options = RETENTION_DAYS.map { it to context.getString(R.string.log_days, it) },
            selected = config.retentionDays,
            onSelect = { days ->
                onUpdateConfig { it.copy(logCollect = it.logCollect.copy(retentionDays = days)) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.CLEAR -> ConfirmDialog(
            title = stringResource(R.string.log_clear_title),
            text = stringResource(R.string.log_clear_text),
            confirmLabel = stringResource(R.string.log_clear_action),
            destructive = true,
            onConfirm = {
                dialog = null
                onClear()
            },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
    val presets = config.presets.toSet()
    Column(Modifier.fillMaxSize()) {
        DetailTopBar(title = R.string.log_collect_title, onBack = onBack) {
            IconButton(onClick = onRefresh) {
                Icon(Icons.Outlined.Refresh, contentDescription = stringResource(R.string.log_refresh))
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(Spacing.Medium),
            verticalArrangement = Arrangement.spacedBy(Spacing.Medium),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.XSmall)) {
                    Text(
                        text = stringResource(
                            R.string.log_collect_state_line,
                            collectStateLabel(context, config, logs.collecting),
                            logs.items.size,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    logs.lastError?.let { message ->
                        Text(
                            text = message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            item {
                SettingsSection(stringResource(R.string.log_section_collect)) {
                    switchItem(
                        title = context.getString(R.string.log_enable),
                        summary = context.getString(R.string.log_enable_summary),
                        checked = config.enabled,
                        onCheckedChange = { enabled ->
                            onUpdateConfig {
                                it.copy(logCollect = it.logCollect.copy(enabled = enabled))
                            }
                        },
                    )
                    switchItem(
                        title = context.getString(R.string.log_boot_trigger),
                        summary = context.getString(R.string.log_boot_trigger_summary),
                        checked = config.bootTrigger,
                        onCheckedChange = { enabled ->
                            onUpdateConfig {
                                it.copy(logCollect = it.logCollect.copy(bootTrigger = enabled))
                            }
                        },
                    )
                }
            }
            item {
                SettingsSection(stringResource(R.string.log_triggers)) {
                    item(
                        title = context.getString(R.string.log_keywords),
                        summary = keywordsSummary(context, config),
                        onClick = { dialog = LogDialog.KEYWORDS },
                        trailing = { Chevron() },
                    )
                    LogPreset.entries.forEach { preset ->
                        val checked = preset.name in presets
                        item(
                            title = presetLabel(context, preset),
                            onClick = {
                                onUpdateConfig { current ->
                                    val selected = current.logCollect.presets
                                    val next = if (preset.name in selected) {
                                        selected.filterNot { it == preset.name }
                                    } else {
                                        selected + preset.name
                                    }
                                    current.copy(logCollect = current.logCollect.copy(presets = next))
                                }
                            },
                            trailing = { Checkbox(checked = checked, onCheckedChange = null) },
                        )
                    }
                }
            }
            item {
                SettingsSection(stringResource(R.string.log_save_retention)) {
                    item(
                        title = context.getString(R.string.log_post_trigger),
                        summary = postTriggerLabel(context, config.postTriggerSeconds),
                        onClick = { dialog = LogDialog.POST_TRIGGER },
                        trailing = { Chevron() },
                    )
                    item(
                        title = context.getString(R.string.log_retention),
                        summary = context.getString(R.string.log_retention_summary),
                        trailing = {
                            Text(
                                text = context.getString(R.string.log_days, config.retentionDays),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        },
                        onClick = { dialog = LogDialog.RETENTION },
                    )
                    row {
                        Column(
                            modifier = Modifier.padding(
                                horizontal = Spacing.Medium,
                                vertical = Spacing.Small,
                            ),
                            verticalArrangement = Arrangement.spacedBy(Spacing.Small),
                        ) {
                            FilledTonalButton(
                                onClick = onCaptureNow,
                                enabled = config.enabled && logs.collecting,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Save,
                                    contentDescription = null,
                                    modifier = Modifier.size(Spacing.IconSmall),
                                )
                                Spacer(Modifier.width(Spacing.Small))
                                Text(stringResource(R.string.log_capture_now))
                            }
                            OutlinedButton(
                                onClick = { dialog = LogDialog.CLEAR },
                                enabled = logs.items.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(Spacing.IconSmall),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                                Spacer(Modifier.width(Spacing.Small))
                                Text(
                                    stringResource(R.string.log_clear_items),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
            item {
                Text(
                    text = stringResource(R.string.log_items_title),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (logs.items.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.log_items_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                items(logs.items, key = { it.id }) { item ->
                    LogItemCard(
                        item = item,
                        onOpen = { viewer = item },
                        onDelete = { deleteTarget = item },
                    )
                }
            }
        }
    }
    DeleteDialog(deleteTarget, onClear = { deleteTarget = null }, onDelete = onDelete)
}

private enum class LogDialog { KEYWORDS, POST_TRIGGER, RETENTION, CLEAR }

@Composable
private fun Chevron() {
    Icon(
        imageVector = Icons.Outlined.ChevronRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun LogItemCard(item: LogItem, onOpen: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    OutlinedCard(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.Medium, top = Spacing.Small, bottom = Spacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Spacing.XSmall),
            ) {
                Text(
                    text = itemReasonLabel(context, item),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = timeLabel(item.startedAt),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (item.closedAt == null) {
                    Text(
                        text = stringResource(R.string.log_collecting_now),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            IconButton(
                onClick = onDelete,
                enabled = item.closedAt != null,
            ) {
                Icon(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = stringResource(R.string.log_delete),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun DeleteDialog(
    target: LogItem?,
    onClear: () -> Unit,
    onDelete: (String) -> Unit,
) {
    if (target == null) return
    val context = LocalContext.current
    ConfirmDialog(
        title = stringResource(R.string.log_delete_title),
        text = "${itemReasonLabel(context, target)}\n${timeLabel(target.startedAt)}",
        confirmLabel = stringResource(R.string.log_delete),
        destructive = true,
        onConfirm = {
            onClear()
            onDelete(target.id)
        },
        onDismiss = onClear,
    )
}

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
private fun LogItemDetail(
    item: LogItem,
    kind: LogKind,
    onKind: (LogKind) -> Unit,
    onBack: () -> Unit,
    onDelete: () -> Unit,
    loadLog: suspend (LogItem, LogKind) -> LogText,
) {
    val context = LocalContext.current
    var text by remember(item.id, kind) { mutableStateOf<LogText?>(null) }
    var error by remember(item.id, kind) { mutableStateOf<String?>(null) }
    LaunchedEffect(item.id, kind) {
        text = null
        error = null
        try {
            text = loadLog(item, kind)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: context.getString(R.string.log_read_failed)
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        DetailTopBar(title = R.string.log_detail_title, onBack = onBack) {
            IconButton(onClick = onDelete, enabled = item.closedAt != null) {
                Icon(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = stringResource(R.string.log_delete),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
        Column(modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.XSmall)) {
            Text(
                text = itemReasonLabel(context, item),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "${timeLabel(item.startedAt)} · " + stringResource(
                    if (item.closedAt == null) R.string.log_status_open else R.string.log_status_closed,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
            horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            LogKind.entries.forEach { entry ->
                FilterChip(
                    selected = kind == entry,
                    onClick = { if (kind != entry) onKind(entry) },
                    label = {
                        Text(
                            stringResource(
                                if (entry == LogKind.LOGCAT) {
                                    R.string.log_kind_logcat
                                } else {
                                    R.string.log_kind_dmesg
                                },
                            ),
                        )
                    },
                )
            }
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val loaded = text
            when {
                error != null -> Text(
                    text = error!!,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(Spacing.Medium),
                )
                loaded == null -> Text(
                    text = stringResource(R.string.log_reading),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(Spacing.Medium),
                )
                loaded.lines.isEmpty() -> Text(
                    text = stringResource(R.string.log_empty_file),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(Spacing.Medium),
                )
                else -> LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = Spacing.Small),
                ) {
                    if (loaded.truncated) {
                        item {
                            Text(
                                text = stringResource(R.string.log_truncated, loaded.lines.size),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    items(loaded.lines) { line ->
                        Text(
                            text = line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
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

private fun collectStateLabel(
    context: android.content.Context,
    config: LogCollectConfig,
    collecting: Boolean,
): String =
    when {
        !config.enabled -> context.getString(R.string.log_state_disabled)
        collecting -> context.getString(R.string.log_state_collecting)
        else -> context.getString(R.string.log_state_waiting)
    }

private fun keywordsSummary(context: android.content.Context, config: LogCollectConfig): String {
    val names = config.presets.mapNotNull { presetLabelOrNull(context, it) } + config.keywords
    return if (names.isEmpty()) {
        context.getString(R.string.log_keywords_none)
    } else {
        names.joinToString(context.getString(R.string.log_keywords_separator))
    }
}

private fun itemReasonLabel(context: android.content.Context, item: LogItem): String =
    when (item.reason) {
        LogReason.BOOT -> context.getString(R.string.log_reason_boot)
        LogReason.MANUAL -> context.getString(R.string.log_reason_manual)
        LogReason.KEYWORD -> context.getString(R.string.log_reason_keyword, item.trigger.orEmpty())
        LogReason.PRESET -> {
            val preset = item.preset?.let { presetLabelOrNull(context, it) }
            context.getString(R.string.log_reason_preset, preset ?: item.trigger.orEmpty())
        }
    }

private fun presetLabel(context: android.content.Context, preset: LogPreset): String =
    context.getString(
        when (preset) {
            LogPreset.FORCE_STOP -> R.string.log_preset_force_stop
            LogPreset.CRASH -> R.string.log_preset_crash
            LogPreset.APP_START -> R.string.log_preset_app_start
            LogPreset.PACKAGE_CHANGE -> R.string.log_preset_package_change
        },
    )

private fun presetLabelOrNull(context: android.content.Context, name: String): String? =
    LogPreset.fromName(name)?.let { presetLabel(context, it) }

private fun postTriggerLabel(context: android.content.Context, seconds: Int): String =
    when {
        seconds == 0 -> context.getString(R.string.log_post_snapshot)
        seconds % 60 == 0 -> context.getString(R.string.log_minutes, seconds / 60)
        else -> context.getString(R.string.log_seconds, seconds)
    }

private fun timeLabel(epochMs: Long): String =
    DateFormat.getDateTimeInstance().format(Date(epochMs))
