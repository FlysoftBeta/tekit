package app.tekit.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.logs.LogItem
import app.tekit.logs.LogKind
import app.tekit.logs.LogText
import app.tekit.state.AppConfig
import app.tekit.state.LogCollectConfig
import kotlinx.coroutines.CancellationException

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
) {
    val context = LocalContext.current
    var confirmClear by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<LogItem?>(null) }
    LaunchedEffect(Unit) { onRefresh() }
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.logs_entries, logs.items.size)) {
                if (logs.items.isEmpty()) {
                    SectionRow { Hint(stringResource(R.string.logs_empty)) }
                }
                logs.items.forEach { item ->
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
                    Text(
                        text = message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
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
    loadLog: suspend (LogItem, LogKind) -> LogText,
) {
    if (item == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val context = LocalContext.current
    var kind by rememberSaveable { mutableStateOf(LogKind.LOGCAT) }
    var confirmDelete by remember { mutableStateOf(false) }
    var text by remember(item.id, kind) { mutableStateOf<LogText?>(null) }
    var error by remember(item.id, kind) { mutableStateOf<String?>(null) }
    LaunchedEffect(item.id, kind) {
        try {
            text = loadLog(item, kind)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: context.getString(R.string.log_read_failed)
        }
    }
    PageFrame(
        title = R.string.log_detail_title,
        onBack = onBack,
        actions = { DeleteLogButton(item) { confirmDelete = true } },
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
            LogBody(text, error)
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

@Composable
private fun LogBody(text: LogText?, error: String?) {
    when {
        error != null -> LogMessage(error, MaterialTheme.colorScheme.error)
        text == null -> LogMessage(stringResource(R.string.log_reading))
        text.lines.isEmpty() -> LogMessage(stringResource(R.string.log_empty_file))
        else -> LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Spacing.Medium),
        ) {
            if (text.truncated) {
                item { Hint(stringResource(R.string.log_truncated, text.lines.size)) }
            }
            items(text.lines) { line ->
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

@Composable
private fun LogMessage(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        text = text,
        modifier = Modifier.padding(Spacing.Medium),
        color = color,
        style = MaterialTheme.typography.bodyMedium,
    )
}
