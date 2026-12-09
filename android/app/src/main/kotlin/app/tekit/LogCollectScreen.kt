package app.tekit

import android.content.Context
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.protocol.LogItem
import app.tekit.protocol.LogKind
import app.tekit.protocol.LogTriggerReason
import app.tekit.ui.ActionFeedback
import app.tekit.ui.DetailTopBar
import app.tekit.ui.SettingsPage
import app.tekit.ui.SettingsSection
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
        LogDialog.KEYWORD -> KeywordDialog(
            onAdd = {
                config.addLogKeyword(it)
                dialog = null
            },
            onDismiss = { dialog = null },
        )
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
        null -> Unit
    }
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
                SettingsSection(null) {
                    switchItem(
                        title = context.getString(R.string.log_collect_enabled),
                        summary = context.getString(R.string.log_collect_enabled_summary),
                        checked = log.enabled,
                        onCheckedChange = config::setLogEnabled,
                    )
                    switchItem(
                        title = context.getString(R.string.log_collect_boot),
                        summary = context.getString(R.string.log_collect_boot_summary),
                        checked = log.bootTrigger,
                        onCheckedChange = config::setLogBootTrigger,
                    )
                    item(
                        title = context.getString(R.string.log_collect_post),
                        summary = context.getString(R.string.log_collect_post_summary),
                        onClick = { dialog = LogDialog.POST_TRIGGER },
                        trailing = { Text(postTriggerLabel(context, log.postTriggerSeconds)) },
                    )
                    item(
                        title = context.getString(R.string.log_collect_retention),
                        onClick = { dialog = LogDialog.RETENTION },
                        trailing = { Text(context.getString(R.string.log_collect_days, log.retentionDays)) },
                    )
                }
                SettingsSection(stringResource(R.string.log_collect_keywords)) {
                    for (keyword in log.keywords) {
                        item(
                            title = keyword,
                            trailing = {
                                IconButton(onClick = { config.removeLogKeyword(keyword) }) {
                                    Icon(
                                        painterResource(R.drawable.ic_close),
                                        contentDescription = stringResource(R.string.log_collect_keyword_remove),
                                    )
                                }
                            },
                        )
                    }
                    item(
                        title = context.getString(R.string.log_collect_keyword_add),
                        summary = context.getString(R.string.log_collect_keywords_summary),
                        onClick = { dialog = LogDialog.KEYWORD },
                    )
                }
                if (connection.connected) {
                    SettingsSection(stringResource(R.string.log_items)) {
                        item(
                            title = context.getString(R.string.log_collect_now),
                            summary = context.getString(R.string.log_collect_now_summary),
                            onClick = if (state.action == ActionState.Running) null else logs::triggerNow,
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
                    if (state.items?.isEmpty() == true) {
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
}

private enum class LogDialog { KEYWORD, POST_TRIGGER, RETENTION }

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
private fun KeywordDialog(onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.log_collect_keyword_add)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(stringResource(R.string.log_collect_keyword_hint)) },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(enabled = value.isNotBlank(), onClick = { onAdd(value) }) { Text(stringResource(R.string.dialog_ok)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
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

/** `BOOT`, `MANUAL` or `KEYWORD:<keyword>` as teksystemd wrote it into the item. */
private fun reasonLabel(context: Context, reason: String): String = when {
    reason == LogTriggerReason.BOOT.name -> context.getString(R.string.log_reason_boot)
    reason == LogTriggerReason.MANUAL.name -> context.getString(R.string.log_reason_manual)
    reason.startsWith("${LogTriggerReason.KEYWORD.name}:") ->
        context.getString(R.string.log_reason_keyword, reason.removePrefix("${LogTriggerReason.KEYWORD.name}:"))
    else -> reason
}
