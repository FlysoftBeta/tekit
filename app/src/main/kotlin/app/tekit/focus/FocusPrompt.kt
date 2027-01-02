package app.tekit.focus

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.tekit.R
import app.tekit.ui.DOCK_ACTION_ICON_DP
import app.tekit.ui.DockActionFace
import app.tekit.ui.DockActionTargetSize
import app.tekit.ui.TekitIcons
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.ZoneId

internal val FocusIntent.color get() = when (this) {
    FocusIntent.Quick -> Color(0xFF738FA6)
    FocusIntent.Study -> Color(0xFF4E977B)
    FocusIntent.Explore -> Color(0xFF927BB5)
    FocusIntent.Entertainment -> Color(0xFFC58A4F)
}

private val FocusIntent.icon: ImageVector get() = when (this) {
    FocusIntent.Quick -> TekitIcons.Bolt
    FocusIntent.Study -> TekitIcons.Document
    FocusIntent.Explore -> TekitIcons.Locate
    FocusIntent.Entertainment -> TekitIcons.Play
}

@Composable
internal fun FocusIntent.label() = stringResource(when (this) {
    FocusIntent.Quick -> R.string.focus_quick
    FocusIntent.Study -> R.string.focus_study
    FocusIntent.Explore -> R.string.focus_explore
    FocusIntent.Entertainment -> R.string.focus_entertainment
})

internal fun focusAppLabel(context: Context, packageName: String): String = try {
    @Suppress("DEPRECATION")
    context.packageManager.getApplicationInfo(packageName, 0).loadLabel(context.packageManager).toString()
} catch (_: PackageManager.NameNotFoundException) {
    packageName
}

internal fun LocalDate.focusStart(zone: ZoneId = ZoneId.systemDefault()): Long =
    atStartOfDay(zone).toInstant().toEpochMilli()

@Composable
internal fun focusDuration(millis: Long): String {
    val minutes = millis / MINUTE_MS
    return when {
        millis in 1 until MINUTE_MS -> stringResource(R.string.focus_under_minute)
        minutes < 60 -> stringResource(R.string.focus_minutes, minutes)
        minutes % 60L == 0L -> stringResource(R.string.focus_hours, minutes / 60)
        else -> stringResource(R.string.focus_hours_minutes, minutes / 60, minutes % 60)
    }
}

@Composable
internal fun FocusDockControl(record: FocusRecord, store: FocusStore) {
    val now by produceState(SystemClock.elapsedRealtime(), record.lease) {
        while (true) {
            value = SystemClock.elapsedRealtime()
            val left = (record.active(value, store.boot)?.deadline ?: break) - value
            delay((left - 1) % 1_000 + 1)
        }
    }
    val lease = record.active(now, store.boot)
    var showDialog by rememberSaveable(lease?.deadline) { mutableStateOf(false) }
    val left = (lease?.deadline ?: now) - now
    val seconds = (left + 999) / 1_000
    val clock = stringResource(R.string.focus_clock, seconds / 60, seconds % 60)
    val remaining = stringResource(R.string.focus_remaining, clock)
    val label = lease?.session?.intent?.label() ?: stringResource(R.string.focus_start_session)
    IconButton(
        onClick = { showDialog = true },
        modifier = Modifier.size(DockActionTargetSize).semantics {
            contentDescription = label
            if (lease != null) stateDescription = remaining
        },
    ) {
        val scheme = MaterialTheme.colorScheme
        DockActionFace(
            color = if (lease == null) scheme.secondaryContainer else scheme.surfaceContainerHigh,
            modifier = Modifier.clearAndSetSemantics {},
        ) {
            if (lease == null) {
                Icon(TekitIcons.Timer, null, Modifier.size(DOCK_ACTION_ICON_DP.dp), tint = scheme.onSecondaryContainer)
            } else {
                val progress = (left.toFloat() / (lease.session.plannedMinutes * MINUTE_MS)).coerceIn(0f, 1f)
                CircularProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxSize(),
                    color = lease.session.intent.color,
                    trackColor = scheme.outlineVariant,
                    strokeWidth = 2.dp,
                    gapSize = 0.dp,
                )
                Text(
                    clock,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace, fontSize = 10.sp, letterSpacing = 0.sp,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
    if (showDialog) {
        if (lease == null) {
            Dialog(
                onDismissRequest = { showDialog = false },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                FocusPrompt(null, record, { showDialog = false }) { intent, minutes ->
                    if (store.start(intent, minutes)) showDialog = false
                }
            }
        } else {
            AlertDialog(
                onDismissRequest = { showDialog = false },
                icon = { Icon(lease.session.intent.icon, null) },
                title = { Text(label) },
                text = { Text(remaining) },
                confirmButton = {
                    TextButton(onClick = {
                        store.end()
                        showDialog = false
                    }) { Text(stringResource(R.string.focus_end_session)) }
                },
                dismissButton = {
                    TextButton(onClick = { showDialog = false }) { Text(stringResource(R.string.focus_back)) }
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FocusPrompt(
    appName: String?,
    record: FocusRecord,
    onBack: () -> Unit,
    onStart: (FocusIntent, Int) -> Unit,
) {
    var intent by rememberSaveable { mutableStateOf<FocusIntent?>(null) }
    var minutes by rememberSaveable { mutableLongStateOf(0L) }
    BackHandler(onBack = onBack)
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
        Surface(
            Modifier.widthIn(max = 520.dp).fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shadowElevation = 12.dp,
        ) {
            Column {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                            Icon(TekitIcons.Timer, null, Modifier.padding(10.dp).size(24.dp))
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            appName?.let {
                                Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(
                                stringResource(if (appName == null) R.string.focus_start_session else R.string.focus_question),
                                style = MaterialTheme.typography.headlineSmall,
                            )
                        }
                    }
                    val shape = RoundedCornerShape(14.dp)
                    FlowRow(
                        Modifier.fillMaxWidth().selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        maxItemsInEachRow = 2,
                    ) {
                        FocusIntent.entries.forEach { choice ->
                            val selected = intent == choice
                            Row(
                                Modifier.weight(1f).widthIn(min = 105.dp).heightIn(min = 52.dp)
                                    .clip(shape)
                                    .background(choice.color.copy(alpha = if (selected) 0.24f else 0.09f))
                                    .border(1.dp, if (selected) choice.color else MaterialTheme.colorScheme.outlineVariant, shape)
                                    .selectable(selected, role = Role.RadioButton) {
                                        if (intent != choice) {
                                            intent = choice
                                            minutes = choice.minutes.singleOrNull()?.toLong() ?: 0L
                                        }
                                    }.padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(if (selected) TekitIcons.Check else choice.icon, null, Modifier.size(18.dp))
                                Text(choice.label(), style = MaterialTheme.typography.titleSmall)
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.focus_duration), style = MaterialTheme.typography.titleSmall)
                        FlowRow(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            val options = intent?.minutes.orEmpty()
                            if (options.isEmpty()) {
                                Text(
                                    stringResource(R.string.focus_choose_duration),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            options.forEach { option ->
                                FilterChip(
                                    selected = minutes == option.toLong(),
                                    onClick = { minutes = option.toLong() },
                                    label = { Text(stringResource(R.string.focus_minutes, option)) },
                                )
                            }
                        }
                    }
                    FocusBreakdown(record, LocalDate.now().focusStart(), System.currentTimeMillis())
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onBack) {
                        Text(stringResource(R.string.focus_back))
                    }
                    Button(
                        onClick = { intent?.let { onStart(it, minutes.toInt()) } },
                        enabled = minutes > 0,
                    ) {
                        Text(stringResource(R.string.focus_start))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FocusBreakdown(record: FocusRecord, from: Long, until: Long) {
    val totals = FocusIntent.entries.associateWith { choice ->
        record.sessions.filter { it.intent == choice }.sumOf { overlap(it.start, it.end, from, until) }
    }.filterValues { it > 0 }
    if (totals.isEmpty()) return
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(16.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Text(stringResource(R.string.focus_proportions), style = MaterialTheme.typography.titleSmall)
        Row(Modifier.fillMaxWidth().height(7.dp).clip(CircleShape)) {
            totals.forEach { (choice, duration) ->
                Box(Modifier.weight(duration.toFloat()).height(7.dp).background(choice.color))
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            maxItemsInEachRow = 2,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            totals.forEach { (choice, duration) ->
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    FocusDot(choice.color)
                    Text(
                        stringResource(R.string.focus_legend, choice.label(), focusDuration(duration)),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
internal fun FocusDot(color: Color) {
    Box(Modifier.size(9.dp).background(color, CircleShape))
}
