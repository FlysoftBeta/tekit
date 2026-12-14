package app.tekit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import app.tekit.logs.LogEvent
import app.tekit.logs.LogFilter
import app.tekit.logs.LogFormat
import app.tekit.logs.LogLevel
import app.tekit.logs.LogLines
import app.tekit.logs.LogRecord
import app.tekit.logs.LogRowRef
import app.tekit.logs.LogSource
import app.tekit.logs.LogView
import app.tekit.logs.LogViewEvent
import app.tekit.logs.LogWaterfall
import app.tekit.state.LogCollectConfig
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A [LogView] with the layout of its events. */
private class LogPage(val view: LogView) {
    val waterfall = LogWaterfall(view)

    /** The color index of every triggering line by its place in the timeline. */
    val nodes: Map<Int, Int> =
        view.events.flatMap { event -> event.nodes.map { it to event.event.color } }.toMap()
}

/** The log stream beside its events. */
@Composable
internal fun LogsScreen(
    config: LogCollectConfig,
    logs: ProductRuntime.LogsState,
    savedFilter: LogFilter,
    exporting: Boolean,
    onBack: () -> Unit,
    onFilterChange: (LogFilter) -> Unit,
    onCaptureNow: () -> Unit,
    onExport: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenExternal: (LogEvent) -> Unit,
    loadView: suspend (LogFilter) -> LogView,
    lines: () -> LogLines,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var filter by remember { mutableStateOf(savedFilter) }
    var page by remember { mutableStateOf<LogPage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by rememberSaveable { mutableStateOf<Long?>(null) }
    var positioned by rememberSaveable { mutableStateOf(false) }
    fun topAnchor(): Int? = page?.view?.let { view ->
        listState.firstVisibleItemIndex.takeIf { it in 0 until view.rowCount }?.let(view::anchorOf)
    }
    // The place in the log to scroll to with the next page. Saved as the line on top, since a row index
    // shifts with every kernel line that is added above it.
    val restore = rememberSaveable(
        saver = Saver<MutableState<Int?>, Int>(
            save = { topAnchor() ?: it.value },
            restore = { mutableStateOf(it) },
        ),
    ) { mutableStateOf(null) }
    val revision by rememberUpdatedState(logs.revision)
    LaunchedEffect(filter) {
        // The rows change with the filter, so the line on top is found again by its place in the log.
        var keep = topAnchor()
        // A build in progress is finished first, so a fast stream cannot keep the page from loading.
        snapshotFlow { revision }.conflate().collect { current ->
            if (current == 0L) return@collect
            try {
                val view = loadView(filter)
                val built = withContext(Dispatchers.Default) { LogPage(view) }
                if (keep != null) restore.value = keep
                keep = null
                page = built
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: context.getString(R.string.log_read_failed)
            }
        }
    }
    // Runs once the list has the rows of the new page; before that their count would cut the target off.
    LaunchedEffect(page) {
        val anchor = restore.value ?: return@LaunchedEffect
        val view = page?.view ?: return@LaunchedEffect
        restore.value = null
        if (view.rowCount > 0) listState.scrollToItem(view.rowAt(anchor))
    }
    fun jump(index: Int) {
        val view = page?.view ?: return
        scope.launch { listState.scrollToItem((view.rowAt(index) - CONTEXT_ROWS).coerceAtLeast(0)) }
    }
    LaunchedEffect(page == null) {
        val view = page?.view ?: return@LaunchedEffect
        if (positioned) return@LaunchedEffect
        positioned = true
        val newest = view.events.lastOrNull { it.nodes.isNotEmpty() } ?: return@LaunchedEffect
        selected = newest.event.id
        jump(newest.nodes.last())
    }
    val current = page?.view?.events?.firstOrNull { it.event.id == selected }

    PageFrame(
        title = R.string.logs_title,
        onBack = onBack,
        actions = {
            IconButton(onClick = onCaptureNow, enabled = config.enabled && logs.collecting) {
                Icon(TekitIcons.Save, stringResource(R.string.logs_capture_now))
            }
            LogFilterButton(
                filter = filter,
                onFilterChange = {
                    filter = it
                    onFilterChange(it)
                },
            )
            IconButton(onClick = { current?.let { onOpenExternal(it.event) } }, enabled = current != null) {
                Icon(TekitIcons.OpenExternal, stringResource(R.string.log_open_external))
            }
            IconButton(onClick = onExport, enabled = !exporting) {
                Icon(
                    TekitIcons.Save,
                    stringResource(if (exporting) R.string.logs_export_running else R.string.logs_export),
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(TekitIcons.Sliders, stringResource(R.string.log_settings_title))
            }
        },
    ) {
        val shown = page
        val message = error ?: logs.lastError
        Column(Modifier.fillMaxSize()) {
            if (message != null) LogMessage(message, MaterialTheme.colorScheme.error)
            when {
                shown == null -> if (message == null) LogMessage(stringResource(R.string.log_reading))
                shown.view.length == 0 -> LogsEmpty(config, logs.collecting, onOpenSettings)
                else -> LogStream(
                    page = shown,
                    selected = current,
                    listState = listState,
                    lines = lines(),
                    onJump = { index, event ->
                        if (event != null) selected = event.id
                        jump(index)
                    },
                )
            }
        }
    }
}

@Composable
private fun LogsEmpty(config: LogCollectConfig, collecting: Boolean, onOpenSettings: () -> Unit) {
    Column(Modifier.padding(Spacing.Medium), verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
        Text(logStateLabel(LocalContext.current, config, collecting), style = MaterialTheme.typography.titleMedium)
        Hint(stringResource(R.string.logs_empty))
        TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.log_settings_title)) }
    }
}

@Composable
private fun LogStream(
    page: LogPage,
    selected: LogViewEvent?,
    listState: LazyListState,
    lines: LogLines,
    onJump: (index: Int, event: LogEvent?) -> Unit,
) {
    val view = page.view
    val visible by remember(view, listState) {
        derivedStateOf {
            val rows = listState.layoutInfo.visibleItemsInfo
            val first = rows.firstOrNull()?.index ?: return@derivedStateOf IntRange.EMPTY
            if (first >= view.rowCount) return@derivedStateOf IntRange.EMPTY
            view.anchorOf(first)..view.anchorOf(rows.last().index.coerceAtMost(view.rowCount - 1))
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val labels = maxWidth >= WaterfallLabelMinWidth
        Row(Modifier.fillMaxSize()) {
            LogWaterfallPane(
                waterfall = page.waterfall,
                selected = selected?.event?.id,
                visible = visible,
                labels = labels,
                onJump = onJump,
                modifier = Modifier
                    .width(logWaterfallWidth(page.waterfall.laneCount, labels))
                    .fillMaxHeight(),
            )
            VerticalDivider()
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (selected != null) LogEventHeader(selected)
                if (view.rowCount == 0) {
                    LogMessage(stringResource(R.string.log_filter_empty))
                } else {
                    LogRows(page, listState, lines)
                }
            }
        }
    }
}

@Composable
private fun LogEventHeader(selected: LogViewEvent) {
    val context = LocalContext.current
    val event = selected.event
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
        horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(logEventColors()[event.color]))
        Text(
            text = logReasonLabel(context, event),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleSmall,
        )
        val summary = stringResource(
            if (event.open) R.string.logs_event_open else R.string.logs_event_lines,
            selected.end - selected.start,
        )
        val time = event.nodes.firstOrNull()?.let { logTimeLabel(it.time) }
        Text(
            text = listOfNotNull(summary, time).joinToString(" · "),
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun LogRows(page: LogPage, listState: LazyListState, lines: LogLines) {
    val view = page.view
    val colors = logEventColors()
    val format = remember(view) { LogFormat() }
    SelectionContainer {
        LazyColumn(
            modifier = Modifier.fillMaxSize().horizontalScroll(rememberScrollState()),
            state = listState,
        ) {
            items(
                count = view.rowCount,
                key = { index ->
                    val row = view.row(index)
                    "${row.source.ordinal}:${row.order}:${row.line}:${row.gap}"
                },
            ) { index ->
                val row = view.row(index)
                if (row.gap) {
                    // The note is not log text and stays out of a copy.
                    DisableSelection { GapRow() }
                } else {
                    val node = if (row.source == LogSource.LOGCAT) page.nodes[view.anchorOf(index)] else null
                    LogRow(row, lines, format, node?.let { colors[it] })
                }
            }
        }
    }
}

@Composable
private fun GapRow() {
    Hint(
        text = stringResource(R.string.logs_gap),
        modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
    )
}

/** One log line in its level's color; a line that triggered an event carries the event's [mark]. */
@Composable
private fun LogRow(row: LogRowRef, lines: LogLines, format: LogFormat, mark: Color?) {
    val record by produceState<LogRecord?>(lines.peek(row), row) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                try {
                    lines.load(row)
                } catch (failure: IOException) {
                    null
                }
            }
        }
    }
    Row(Modifier.height(IntrinsicSize.Min)) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(mark ?: Color.Transparent))
        Text(
            text = record?.let { format.line(row.source, it) }.orEmpty(),
            modifier = Modifier
                .background(if (mark != null) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
                .padding(start = Spacing.Small, end = Spacing.Medium),
            color = record?.level?.let { logLevelColor(it) } ?: MaterialTheme.colorScheme.onSurface,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = if (mark != null) FontWeight.Bold else null,
            softWrap = false,
        )
    }
}

/** The filter action of the top bar with its popover; the icon is tinted while a filter applies. */
@Composable
private fun LogFilterButton(filter: LogFilter, onFilterChange: (LogFilter) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = TekitIcons.Filter,
                contentDescription = stringResource(R.string.log_filter),
                tint = if (filter.isActive) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Column(
                modifier = Modifier
                    .width(FilterPopoverWidth)
                    .padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
                verticalArrangement = Arrangement.spacedBy(Spacing.Small),
            ) {
                SourceFilter(filter, onFilterChange)
                LevelFilter(filter, onFilterChange)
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

/** At least one source stays selected; with both the lines are interleaved by time. */
@Composable
private fun SourceFilter(filter: LogFilter, onFilterChange: (LogFilter) -> Unit) {
    Text(stringResource(R.string.log_filter_source), style = MaterialTheme.typography.titleSmall)
    Hint(stringResource(R.string.log_filter_source_hint))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
        LogSource.entries.forEach { source ->
            val selected = source in filter.sources
            FilterChip(
                selected = selected,
                onClick = {
                    val sources = if (selected) filter.sources - source else filter.sources + source
                    if (sources.isNotEmpty()) onFilterChange(filter.copy(sources = sources))
                },
                label = {
                    Text(
                        stringResource(
                            when (source) {
                                LogSource.LOGCAT -> R.string.log_kind_logcat
                                LogSource.DMESG -> R.string.log_kind_dmesg
                            },
                        ),
                    )
                },
            )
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

/** From this width on the bars carry labels. */
private val WaterfallLabelMinWidth = 600.dp

/** How many rows stay above the line a jump leads to. */
private const val CONTEXT_ROWS = 3
