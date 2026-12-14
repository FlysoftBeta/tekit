package app.tekit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.logs.LogFilter
import app.tekit.logs.LogItem
import app.tekit.logs.LogKind
import app.tekit.logs.LogLevel
import app.tekit.logs.LogLine
import app.tekit.logs.LogText
import app.tekit.state.AppConfig
import app.tekit.state.LogCollectConfig
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** The collection switch and state beside the saved entries. */
@Composable
internal fun LogsScreen(
    config: LogCollectConfig,
    logs: ProductRuntime.LogsState,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onCaptureNow: () -> Unit,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onDelete: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenEntry: (LogItem) -> Unit,
    matches: suspend (LogItem, List<String>) -> Boolean,
) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    val terms = remember(query) { query.split(Regex("\\s+")).filter { it.isNotEmpty() } }
    // The key is the whole record, so an entry is searched again once its window has closed.
    val verdicts = remember(terms) { mutableStateMapOf<LogItem, Boolean>() }
    LaunchedEffect(terms, logs.items) {
        if (terms.isEmpty()) return@LaunchedEffect
        delay(SEARCH_DEBOUNCE_MS)
        for (item in logs.items) {
            if (item in verdicts) continue
            verdicts[item] = try {
                matches(item, terms)
            } catch (failure: IOException) {
                // The entry was deleted while it was read.
                false
            }
        }
    }
    val shown = if (terms.isEmpty()) logs.items else logs.items.filter { verdicts[it] == true }
    var confirmClear by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<LogItem?>(null) }
    LaunchedEffect(Unit) { onRefresh() }
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.logs_entries, logs.items.size)) {
                if (logs.items.isEmpty()) {
                    SectionRow { Hint(stringResource(R.string.logs_empty)) }
                } else {
                    SectionRow { LogSearchField(query, onQueryChange = { query = it }) }
                }
                if (terms.isNotEmpty()) {
                    if (logs.items.any { it !in verdicts }) {
                        SectionRow { Hint(stringResource(R.string.logs_searching)) }
                    } else if (shown.isEmpty() && logs.items.isNotEmpty()) {
                        SectionRow { Hint(stringResource(R.string.logs_search_empty)) }
                    }
                }
                shown.forEach { item ->
                    LogEntryRow(
                        item = item,
                        onOpen = { onOpenEntry(item) },
                        onDelete = { deleteTarget = item },
                    )
                }
            }
            if (logs.items.isNotEmpty()) {
                TextButton(onClick = { confirmClear = true }) {
                    ButtonIcon(TekitIcons.Delete)
                    Text(stringResource(R.string.logs_clear))
                }
            }
        },
    ) {
        SettingsSection(stringResource(R.string.logs_collect)) {
            SwitchItem(
                title = stringResource(R.string.logs_enable),
                summary = logStateLabel(context, config, logs.collecting),
                icon = TekitIcons.Logs,
                checked = config.enabled,
                onCheckedChange = { enabled ->
                    onUpdateConfig { it.copy(logCollect = it.logCollect.copy(enabled = enabled)) }
                },
            )
            LinkItem(
                title = stringResource(R.string.log_settings_title),
                summary = stringResource(R.string.log_settings_summary),
                icon = TekitIcons.Sliders,
                onClick = onOpenSettings,
            )
            logs.lastError?.let { message ->
                SectionRow {
                    SelectionContainer {
                        Text(
                            text = message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
        FilledTonalButton(
            onClick = onCaptureNow,
            enabled = config.enabled && logs.collecting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            ButtonIcon(TekitIcons.Save)
            Text(stringResource(R.string.logs_capture_now))
        }
    }
    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.logs_clear_title),
            text = stringResource(R.string.logs_clear_text),
            confirmLabel = stringResource(R.string.logs_clear_action),
            destructive = true,
            onConfirm = {
                confirmClear = false
                onClear()
            },
            onDismiss = { confirmClear = false },
        )
    }
    deleteTarget?.let { item ->
        DeleteLogDialog(
            item = item,
            onConfirm = {
                deleteTarget = null
                onDelete(item.id)
            },
            onDismiss = { deleteTarget = null },
        )
    }
}

@Composable
private fun LogSearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(stringResource(R.string.logs_search)) },
        leadingIcon = { Icon(TekitIcons.Search, contentDescription = null) },
        trailingIcon = if (query.isEmpty()) {
            null
        } else {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(TekitIcons.Close, stringResource(R.string.logs_search_clear))
                }
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
    )
}

@Composable
private fun LogEntryRow(item: LogItem, onOpen: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    SettingsItem(
        title = logReasonLabel(context, item),
        summary = if (item.closedAt == null) {
            stringResource(R.string.logs_entry_open, logTimeLabel(item.startedAt))
        } else {
            logTimeLabel(item.startedAt)
        },
        onClick = onOpen,
        trailing = { DeleteLogButton(item, onDelete) },
    )
}

/** An entry that is still collecting cannot be deleted. */
@Composable
private fun DeleteLogButton(item: LogItem, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = item.closedAt != null) {
        Icon(
            imageVector = TekitIcons.Delete,
            contentDescription = stringResource(R.string.log_delete),
        )
    }
}

@Composable
private fun DeleteLogDialog(item: LogItem, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmDialog(
        title = stringResource(R.string.log_delete_title),
        text = "${logReasonLabel(LocalContext.current, item)}\n${logTimeLabel(item.startedAt)}",
        confirmLabel = stringResource(R.string.log_delete),
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/** One entry's log files. A null [item] was deleted, so its page closes. */
@Composable
internal fun LogEntryScreen(
    item: LogItem?,
    onBack: () -> Unit,
    onDelete: (String) -> Unit,
    onOpenExternal: (LogItem, LogKind) -> Unit,
    loadLog: suspend (LogItem, LogKind, LogFilter) -> LogText,
) {
    if (item == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val context = LocalContext.current
    var kind by rememberSaveable { mutableStateOf(LogKind.LOGCAT) }
    var confirmDelete by remember { mutableStateOf(false) }
    var filter by remember(item.id) { mutableStateOf(LogFilter()) }
    // dmesg lines carry no level, so only the keywords apply to them.
    val applied = if (kind == LogKind.DMESG) filter.copy(levels = emptySet()) else filter
    var text by remember(item.id, kind, applied) { mutableStateOf<LogText?>(null) }
    var error by remember(item.id, kind, applied) { mutableStateOf<String?>(null) }
    val listState = remember(item.id, kind, applied) { LazyListState() }
    var locating by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id, kind, applied) {
        try {
            text = loadLog(item, kind, applied)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: context.getString(R.string.log_read_failed)
        }
    }
    LaunchedEffect(text, locating) {
        val loaded = text ?: return@LaunchedEffect
        if (!locating) return@LaunchedEffect
        val index = loaded.lines.indexOfFirst { it.number == item.triggerLine }
        if (index >= 0) {
            val gap = if (loaded.omitted > 0 && index >= loaded.omittedAt) 1 else 0
            listState.scrollToItem((index + gap - LOCATE_CONTEXT_LINES).coerceAtLeast(0))
        }
        locating = false
    }
    PageFrame(
        title = R.string.log_detail_title,
        onBack = onBack,
        actions = {
            IconButton(
                onClick = {
                    kind = LogKind.LOGCAT
                    locating = true
                },
                enabled = item.triggerLine != null,
            ) {
                Icon(TekitIcons.Locate, stringResource(R.string.log_locate_trigger))
            }
            LogFilterButton(
                filter = filter,
                active = applied.isActive,
                showLevels = kind == LogKind.LOGCAT,
                onFilterChange = { filter = it },
            )
            IconButton(onClick = { onOpenExternal(item, kind) }) {
                Icon(TekitIcons.OpenExternal, stringResource(R.string.log_open_external))
            }
            DeleteLogButton(item) { confirmDelete = true }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(horizontal = Spacing.Medium)) {
                Text(logReasonLabel(context, item), style = MaterialTheme.typography.titleMedium)
                Hint(
                    if (item.closedAt == null) {
                        stringResource(R.string.logs_entry_open, logTimeLabel(item.startedAt))
                    } else {
                        logTimeLabel(item.startedAt)
                    },
                )
            }
            Row(
                modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
                horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
            ) {
                LogKind.entries.forEach { entry ->
                    FilterChip(
                        selected = kind == entry,
                        onClick = { kind = entry },
                        label = {
                            Text(
                                stringResource(
                                    when (entry) {
                                        LogKind.LOGCAT -> R.string.log_kind_logcat
                                        LogKind.DMESG -> R.string.log_kind_dmesg
                                    },
                                ),
                            )
                        },
                    )
                }
            }
            LogBody(
                text = text,
                error = error,
                filtered = applied.isActive,
                triggerLine = item.triggerLine.takeIf { kind == LogKind.LOGCAT },
                listState = listState,
            )
        }
    }
    if (confirmDelete) {
        DeleteLogDialog(
            item = item,
            onConfirm = {
                confirmDelete = false
                onDelete(item.id)
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

/** The filter action of the top bar with its popover; the icon is tinted while a filter applies. */
@Composable
private fun LogFilterButton(
    filter: LogFilter,
    active: Boolean,
    showLevels: Boolean,
    onFilterChange: (LogFilter) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = TekitIcons.Filter,
                contentDescription = stringResource(R.string.log_filter),
                tint = if (active) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Column(
                modifier = Modifier
                    .width(FilterPopoverWidth)
                    .padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
                verticalArrangement = Arrangement.spacedBy(Spacing.Small),
            ) {
                if (showLevels) LevelFilter(filter, onFilterChange)
                KeywordFilter(filter, onFilterChange)
                TextButton(
                    onClick = { onFilterChange(LogFilter()) },
                    enabled = filter.isActive,
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text(stringResource(R.string.log_filter_reset))
                }
            }
        }
    }
}

@Composable
private fun LevelFilter(filter: LogFilter, onFilterChange: (LogFilter) -> Unit) {
    Text(stringResource(R.string.log_filter_level), style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
        LogLevel.entries.forEach { level ->
            val selected = level in filter.levels
            FilterChip(
                selected = selected,
                onClick = {
                    val levels = if (selected) filter.levels - level else filter.levels + level
                    onFilterChange(filter.copy(levels = levels))
                },
                label = {
                    Text(
                        text = level.name.lowercase().replaceFirstChar(Char::uppercase),
                        color = logLevelColor(level),
                    )
                },
            )
        }
    }
}

@Composable
private fun KeywordFilter(filter: LogFilter, onFilterChange: (LogFilter) -> Unit) {
    var value by remember { mutableStateOf("") }
    fun add() {
        val keyword = value.trim()
        if (keyword.isEmpty()) return
        if (keyword !in filter.keywords) {
            onFilterChange(filter.copy(keywords = filter.keywords + keyword))
        }
        value = ""
    }
    Text(stringResource(R.string.log_keywords), style = MaterialTheme.typography.titleSmall)
    Hint(stringResource(R.string.log_filter_keywords_hint))
    if (filter.keywords.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
            filter.keywords.forEach { keyword ->
                InputChip(
                    selected = true,
                    onClick = { onFilterChange(filter.copy(keywords = filter.keywords - keyword)) },
                    label = { Text(keyword, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingIcon = {
                        Icon(
                            imageVector = TekitIcons.Close,
                            contentDescription = stringResource(R.string.log_keyword_remove),
                            modifier = Modifier.size(Spacing.IconSmall),
                        )
                    },
                )
            }
        }
    }
    OutlinedTextField(
        value = value,
        onValueChange = { value = it },
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(stringResource(R.string.log_keyword_add_hint)) },
        trailingIcon = {
            IconButton(onClick = ::add, enabled = value.isNotBlank()) {
                Icon(TekitIcons.Add, stringResource(R.string.log_add))
            }
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { add() }),
    )
}

@Composable
private fun LogBody(
    text: LogText?,
    error: String?,
    filtered: Boolean,
    triggerLine: Int?,
    listState: LazyListState,
) {
    when {
        error != null -> LogMessage(error, MaterialTheme.colorScheme.error)
        text == null -> LogMessage(stringResource(R.string.log_reading))
        text.lines.isEmpty() -> LogMessage(
            stringResource(if (filtered) R.string.log_filter_empty else R.string.log_empty_file),
        )
        // The omission note is not log text and stays out of a copy.
        else -> SelectionContainer {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.Medium),
                state = listState,
            ) {
                items(text.lines.subList(0, text.omittedAt)) { LogLineText(it, it.number == triggerLine) }
                if (text.omitted > 0) {
                    item { DisableSelection { Hint(stringResource(R.string.log_omitted, text.omitted)) } }
                }
                items(text.lines.subList(text.omittedAt, text.lines.size)) {
                    LogLineText(it, it.number == triggerLine)
                }
            }
        }
    }
}

/** One log line in its level's color; the line that triggered the capture is marked. */
@Composable
private fun LogLineText(line: LogLine, trigger: Boolean) {
    Text(
        text = line.text,
        modifier = if (trigger) {
            Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest)
        } else {
            Modifier
        },
        color = line.level?.let { logLevelColor(it) } ?: MaterialTheme.colorScheme.onSurface,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        fontWeight = if (trigger) FontWeight.Bold else null,
        softWrap = false,
    )
}

@Composable
private fun logLevelColor(level: LogLevel): Color {
    val dark = isSystemInDarkTheme()
    return when (level) {
        LogLevel.VERBOSE -> MaterialTheme.colorScheme.onSurfaceVariant
        LogLevel.DEBUG -> if (dark) Color(0xFF90CAF9) else Color(0xFF1565C0)
        LogLevel.INFO -> if (dark) Color(0xFFA5D6A7) else Color(0xFF2E7D32)
        LogLevel.WARN -> if (dark) Color(0xFFFFCC80) else Color(0xFF9A5B00)
        LogLevel.ERROR -> MaterialTheme.colorScheme.error
        LogLevel.FATAL -> if (dark) Color(0xFFCE93D8) else Color(0xFF8E24AA)
    }
}

@Composable
private fun LogMessage(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    SelectionContainer {
        Text(
            text = text,
            modifier = Modifier.padding(Spacing.Medium),
            color = color,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private val FilterPopoverWidth = 340.dp

/** How long the search waits for more typing before it reads the files. */
private const val SEARCH_DEBOUNCE_MS = 300L

/** The lines left visible above the trigger line when the list jumps to it. */
private const val LOCATE_CONTEXT_LINES = 3
