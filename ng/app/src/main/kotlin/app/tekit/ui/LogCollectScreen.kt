package app.tekit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tekit.ProductRuntime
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
            title = "触发后记录时长",
            options = POST_TRIGGER_SECONDS.map { it to postTriggerLabel(it) },
            selected = config.postTriggerSeconds,
            onSelect = { seconds ->
                onUpdateConfig { it.copy(logCollect = it.logCollect.copy(postTriggerSeconds = seconds)) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.RETENTION -> ChoiceDialog(
            title = "保留天数",
            options = RETENTION_DAYS.map { it to "$it 天" },
            selected = config.retentionDays,
            onSelect = { days ->
                onUpdateConfig { it.copy(logCollect = it.logCollect.copy(retentionDays = days)) }
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        LogDialog.CLEAR -> ConfirmDialog(
            title = "清空日志条目",
            text = "删除所有已完成的条目；正在采集的条目保留。",
            confirmLabel = "清空",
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
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("‹ 返回") }
                Text(
                    text = "日志收集",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRefresh) { Text("刷新") }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "采集状态：${collectStateLabel(config, logs.collecting)} · ${logs.items.size} 条",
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
            SettingsSection("收集") {
                SettingRow(
                    title = "启用日志收集",
                    supporting = "App 持有日志流与文件，daemon 只写入管道",
                    trailing = {
                        Switch(
                            checked = config.enabled,
                            onCheckedChange = { enabled ->
                                onUpdateConfig { it.copy(logCollect = it.logCollect.copy(enabled = enabled)) }
                            },
                        )
                    },
                )
                SettingRow(
                    title = "开机时保存",
                    supporting = "采集启动时按当前回看缓冲保存一条",
                    trailing = {
                        Switch(
                            checked = config.bootTrigger,
                            onCheckedChange = { enabled ->
                                onUpdateConfig { it.copy(logCollect = it.logCollect.copy(bootTrigger = enabled)) }
                            },
                        )
                    },
                )
            }
        }
        item {
            SettingsSection("触发条件") {
                SettingRow(
                    title = "关键词",
                    supporting = keywordsSummary(config),
                    onClick = { dialog = LogDialog.KEYWORDS },
                )
                LogPreset.entries.forEach { preset ->
                    val checked = preset.name in presets
                    SettingRow(
                        title = presetLabel(preset),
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
                        trailing = {
                            Checkbox(checked = checked, onCheckedChange = null)
                        },
                    )
                }
            }
        }
        item {
            SettingsSection("保存与保留") {
                SettingRow(
                    title = "触发后记录时长",
                    supporting = postTriggerLabel(config.postTriggerSeconds),
                    onClick = { dialog = LogDialog.POST_TRIGGER },
                )
                SettingRow(
                    title = "保留天数",
                    supporting = "启动与关闭条目时清理更早的记录（至少 1 天）",
                    trailing = { Text("${config.retentionDays} 天") },
                    onClick = { dialog = LogDialog.RETENTION },
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onCaptureNow,
                        enabled = config.enabled && logs.collecting,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("立刻保存一条")
                    }
                    TextButton(
                        onClick = { dialog = LogDialog.CLEAR },
                        enabled = logs.items.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("清空条目", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        item {
            Text("日志条目", style = MaterialTheme.typography.titleMedium)
        }
        if (logs.items.isEmpty()) {
            item {
                Text(
                    text = "暂无日志条目",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            items(logs.items, key = { it.id }) { item ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { viewer = item },
                    shape = MaterialTheme.shapes.large,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(itemReasonLabel(item), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                text = timeLabel(item.startedAt),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (item.closedAt == null) {
                                Text(
                                    text = "采集中…",
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        TextButton(
                            onClick = { deleteTarget = item },
                            enabled = item.closedAt != null,
                        ) {
                            Text("删除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
    DeleteDialog(deleteTarget, onClear = { deleteTarget = null }, onDelete = onDelete)
}

private enum class LogDialog { KEYWORDS, POST_TRIGGER, RETENTION, CLEAR }

@Composable
private fun DeleteDialog(
    target: LogItem?,
    onClear: () -> Unit,
    onDelete: (String) -> Unit,
) {
    if (target == null) return
    ConfirmDialog(
        title = "删除日志条目",
        text = "${itemReasonLabel(target)}\n${timeLabel(target.startedAt)}",
        confirmLabel = "删除",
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
        title = { Text("关键词") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "日志行包含任一关键词时保存一条；不区分大小写。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                config.keywords.forEach { keyword ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(keyword, modifier = Modifier.weight(1f).padding(start = 4.dp))
                        TextButton(
                            onClick = {
                                onUpdateConfig { current ->
                                    current.copy(
                                        logCollect = current.logCollect.copy(
                                            keywords = current.logCollect.keywords.filterNot { it == keyword },
                                        ),
                                    )
                                }
                            },
                        ) {
                            Text("移除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text("添加关键词") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = ::add, enabled = value.isNotBlank()) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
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
            error = failure.message ?: "读取日志失败"
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("‹ 返回") }
            Text(
                text = "日志详情",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDelete, enabled = item.closedAt != null) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        }
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Text(itemReasonLabel(item), style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "${timeLabel(item.startedAt)} · ${if (item.closedAt == null) "采集中" else "已关闭"}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LogKind.entries.forEach { entry ->
                FilterChip(
                    selected = kind == entry,
                    onClick = { if (kind != entry) onKind(entry) },
                    label = { Text(if (entry == LogKind.LOGCAT) "logcat" else "dmesg") },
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
                    modifier = Modifier.padding(16.dp),
                )
                loaded == null -> Text(
                    text = "正在读取…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
                loaded.lines.isEmpty() -> Text(
                    text = "（空）",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
                else -> LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp),
                ) {
                    if (loaded.truncated) {
                        item {
                            Text(
                                text = "仅显示最后 ${loaded.lines.size} 行",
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
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun collectStateLabel(
    config: LogCollectConfig,
    collecting: Boolean,
): String =
    when {
        !config.enabled -> "未启用"
        collecting -> "采集中"
        else -> "已启用，等待 daemon"
    }

private fun keywordsSummary(config: LogCollectConfig): String {
    val names = config.presets.mapNotNull { presetLabelOrNull(it) } + config.keywords
    return if (names.isEmpty()) "未设置" else names.joinToString("、")
}

private fun itemReasonLabel(item: LogItem): String =
    when (item.reason) {
        LogReason.BOOT -> "开机"
        LogReason.MANUAL -> "手动"
        LogReason.KEYWORD -> "关键词：${item.trigger.orEmpty()}"
        LogReason.PRESET -> {
            val preset = item.preset?.let(::presetLabelOrNull)
            "预置：${preset ?: item.trigger.orEmpty()}"
        }
    }

private fun presetLabel(preset: LogPreset): String =
    when (preset) {
        LogPreset.FORCE_STOP -> "强制停止"
        LogPreset.CRASH -> "崩溃"
        LogPreset.APP_START -> "应用启动"
        LogPreset.PACKAGE_CHANGE -> "安装 / 卸载"
    }

private fun presetLabelOrNull(name: String): String? = LogPreset.fromName(name)?.let(::presetLabel)

private fun postTriggerLabel(seconds: Int): String =
    when {
        seconds == 0 -> "仅快照（不记录后续日志）"
        seconds % 60 == 0 -> "${seconds / 60} 分钟"
        else -> "$seconds 秒"
    }

private fun timeLabel(epochMs: Long): String =
    DateFormat.getDateTimeInstance().format(Date(epochMs))
