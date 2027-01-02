package app.tekit.focus

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.tekit.R
import app.tekit.ui.TekitIcons
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun UsageScheduleEditor(
    schedule: UsageSchedule,
    now: ZonedDateTime,
    onUpdate: ((UsageSchedule) -> UsageSchedule) -> Unit,
) {
    val active = schedule.at(now)
    val currentMinute = now.hour * 60 + now.minute
    var expanded by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    var cursor by rememberSaveable { mutableIntStateOf(currentMinute) }
    var enterTime by rememberSaveable { mutableStateOf(false) }
    var mergeAt by rememberSaveable { mutableStateOf<Int?>(null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.focus_usage_periods), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = {
            if (!expanded) cursor = currentMinute
            expanded = !expanded
        }) {
            Text(stringResource(if (expanded) R.string.focus_show_less else R.string.focus_usage_periods_manage))
        }
    }
    if (expanded) {
        TimelineToolbar(
            minute = cursor,
            atBoundary = schedule.periods.any { it.start == cursor },
            onTime = { enterTime = true },
            onSplit = { onUpdate { it.split(cursor) } },
            onMerge = { mergeAt = cursor },
        )
        ScheduleTrack(schedule, cursor, onSeek = { cursor = it })
        QuietText(stringResource(R.string.focus_usage_period_timeline_hint))
    } else {
        ScheduleTrack(schedule, currentMinute)
    }
    if (enterTime) {
        BoundaryDialog(
            title = R.string.focus_usage_period_seek,
            initial = cursor,
            allowed = 0 until DAY_MINUTES,
            confirm = R.string.focus_usage_period_apply_time,
            onClose = { enterTime = false },
        ) {
            cursor = it
            enterTime = false
        }
    }
    mergeAt?.let { boundary ->
        val right = schedule.periods.indexOfFirst { it.start == boundary }
        if (right > 0) {
            val start = schedule.periods[right - 1].start
            val end = schedule.periods.getOrNull(right + 1)?.start ?: DAY_MINUTES
            MergeDialog(
                left = timeRange(start, boundary),
                right = timeRange(boundary, end),
                onClose = { mergeAt = null },
                onMerge = {
                    onUpdate { it.merge(boundary) }
                    mergeAt = null
                },
            )
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        schedule.periods.forEachIndexed { index, period ->
            val end = schedule.periods.getOrNull(index + 1)?.start ?: DAY_MINUTES
            if (expanded || period == active) {
                PeriodRow(period, end, period == active) { editing = period.start }
            }
            if (editing == period.start) {
                EditPeriod(
                    period = period,
                    end = end,
                    minStart = schedule.periods.getOrNull(index - 1)?.start?.plus(1) ?: 0,
                    onClose = { editing = null },
                    onSave = { replacement -> onUpdate { it.edit(period.start, replacement) } },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineToolbar(
    minute: Int,
    atBoundary: Boolean,
    onTime: () -> Unit,
    onSplit: () -> Unit,
    onMerge: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(onClick = onTime) {
            Icon(TekitIcons.Timer, stringResource(R.string.focus_usage_period_seek), Modifier.size(18.dp))
            Text(
                clock(minute), Modifier.padding(start = 6.dp),
                style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
            )
        }
        FilledTonalButton(onClick = onSplit, enabled = !atBoundary) {
            Icon(TekitIcons.Cut, null, Modifier.size(18.dp))
            Text(stringResource(R.string.focus_usage_period_split), Modifier.padding(start = 6.dp))
        }
        OutlinedButton(onClick = onMerge, enabled = atBoundary && minute > 0) {
            Icon(TekitIcons.Merge, null, Modifier.size(18.dp))
            Text(stringResource(R.string.focus_usage_period_merge), Modifier.padding(start = 6.dp))
        }
    }
}

@Composable
private fun ScheduleTrack(schedule: UsageSchedule, minute: Int, onSeek: ((Int) -> Unit)? = null) {
    val fills = schedule.periods.map { period -> period.trackColor() }
    val edge = MaterialTheme.colorScheme.surfaceContainerLow
    val hand = MaterialTheme.colorScheme.onSurface
    val editing = onSeek != null
    val cursorLabel = clock(minute)
    val timelineLabel = stringResource(R.string.focus_usage_period_timeline)
    val labels = if (editing) schedule.periods.map { period -> period.name.ifBlank { clock(period.start) } } else emptyList()
    val textColors = schedule.periods.map { period -> period.trackTextColor() }
    val labelStyle = MaterialTheme.typography.labelSmall
    val measurer = rememberTextMeasurer()
    val gesture = if (onSeek != null) {
        Modifier.progressSemantics(minute.toFloat(), 0f..(DAY_MINUTES - 1).toFloat(), steps = DAY_MINUTES - 2)
            .semantics {
                contentDescription = timelineLabel
                stateDescription = cursorLabel
                setProgress { position ->
                    onSeek(position.roundToInt().coerceIn(0, DAY_MINUTES - 1))
                    true
                }
            }
            .pointerInput(schedule) {
                detectTapGestures { onSeek(schedule.minuteAt(it.x, size.width, 9.dp.toPx())) }
            }
            .pointerInput(schedule) {
                detectHorizontalDragGestures(
                    onDragStart = { onSeek(schedule.minuteAt(it.x, size.width, 9.dp.toPx())) },
                ) { change, _ ->
                    change.consume()
                    onSeek(schedule.minuteAt(change.position.x, size.width, 9.dp.toPx()))
                }
            }
    } else Modifier
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Canvas(Modifier.fillMaxWidth().height(if (editing) 48.dp else 14.dp).then(gesture)) {
                val scale = size.width / DAY_MINUTES
                val top = if (editing) 10.dp.toPx() else 0f
                val gap = if (editing) 2.dp.toPx() else 0f
                val corner = if (editing) 5.dp.toPx() else 2.dp.toPx()
                schedule.periods.forEachIndexed { index, period ->
                    val end = schedule.periods.getOrNull(index + 1)?.start ?: DAY_MINUTES
                    val start = period.start * scale
                    val clipWidth = ((end - period.start) * scale - gap).coerceAtLeast(0f)
                    drawRoundRect(
                        color = fills[index],
                        topLeft = Offset(start + if (index > 0) gap / 2 else 0f, top),
                        size = Size(clipWidth, size.height - top),
                        cornerRadius = CornerRadius(corner),
                    )
                    if (editing && clipWidth >= 46.dp.toPx()) {
                        val inset = 6.dp.toPx()
                        val textTop = top + (size.height - top - labelStyle.lineHeight.toPx()).coerceAtLeast(0f) / 2
                        drawText(
                            measurer,
                            labels[index],
                            topLeft = Offset(start + inset, textTop),
                            style = labelStyle.copy(color = textColors[index]),
                            size = Size(clipWidth - inset * 2, size.height - textTop),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                val x = minute * scale
                drawLine(edge, Offset(x, top), Offset(x, size.height), 4.dp.toPx())
                drawLine(hand, Offset(x, top), Offset(x, size.height), 2.dp.toPx())
                if (editing) {
                    val cap = 4.dp.toPx()
                    drawRoundRect(hand, Offset(x - cap, 0f), Size(cap * 2, top + cap), CornerRadius(cap / 2))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf(0, 360, 720, 1080, DAY_MINUTES).forEach { QuietText(clock(it)) }
            }
        }
    }
}

private fun UsageSchedule.minuteAt(x: Float, width: Int, snapDistance: Float): Int {
    val scale = width.toFloat().coerceAtLeast(1f) / DAY_MINUTES
    val nearest = periods.minBy { abs(it.start * scale - x) }
    return if (abs(nearest.start * scale - x) <= snapDistance) nearest.start
    else (x / scale).roundToInt().coerceIn(0, DAY_MINUTES - 1)
}

@Composable
private fun UsagePeriod.trackColor() = with(MaterialTheme.colorScheme) {
    when {
        autoPause && requireFocus -> tertiary
        autoPause -> secondary
        requireFocus -> primary
        else -> outlineVariant
    }
}

@Composable
private fun UsagePeriod.trackTextColor() = with(MaterialTheme.colorScheme) {
    when {
        autoPause && requireFocus -> onTertiary
        autoPause -> onSecondary
        requireFocus -> onPrimary
        else -> onSurfaceVariant
    }
}

@Composable
private fun PeriodRow(period: UsagePeriod, end: Int, current: Boolean, onEdit: () -> Unit) {
    val range = timeRange(period.start, end)
    val title = period.name.ifBlank { range }
    val flags = stringResource(
        R.string.focus_usage_period_details,
        if (period.autoPause) stringResource(R.string.focus_usage_period_idle_minutes, period.idleMinutes)
        else stringResource(R.string.focus_usage_period_pause_off),
        stringResource(if (period.requireFocus) R.string.focus_usage_period_focus_on else R.string.focus_usage_period_focus_off),
    )
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (current) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainer)
            .clickable(role = Role.Button, onClick = onEdit).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(8.dp).background(period.trackColor(), CircleShape))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                if (current) stringResource(R.string.focus_usage_periods_now, title) else title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (period.name.isNotBlank()) QuietText(range)
            QuietText(flags)
        }
        Icon(TekitIcons.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EditPeriod(
    period: UsagePeriod,
    end: Int,
    minStart: Int,
    onClose: () -> Unit,
    onSave: (UsagePeriod) -> Unit,
) {
    var name by rememberSaveable(period.start) { mutableStateOf(period.name) }
    var start by rememberSaveable(period.start) { mutableStateOf(period.start) }
    var pause by rememberSaveable(period.start) { mutableStateOf(period.autoPause) }
    var idle by rememberSaveable(period.start) { mutableStateOf(period.idleMinutes) }
    var requireFocus by rememberSaveable(period.start) { mutableStateOf(period.requireFocus) }
    var boundaryEditor by rememberSaveable(period.start) { mutableStateOf(false) }
    val cancel = stringResource(R.string.focus_usage_period_cancel)

    AlertDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 440.dp).fillMaxWidth(),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(stringResource(R.string.focus_usage_period_edit), style = MaterialTheme.typography.titleLarge)
                QuietText(timeRange(start, end))
            }
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    name, { name = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.focus_usage_period_name)) }, singleLine = true,
                )
                PeriodSwitch(
                    R.string.focus_usage_period_auto_pause, R.string.focus_usage_period_auto_pause_summary, pause,
                ) { pause = it }
                if (pause) IdleMinutesSelector(idle) { idle = it }
                HorizontalDivider()
                PeriodSwitch(
                    R.string.focus_usage_period_require_focus, R.string.focus_usage_period_require_focus_summary, requireFocus,
                ) { requireFocus = it }
                if (period.start != 0) {
                    HorizontalDivider()
                    TextButton(onClick = { boundaryEditor = true }) {
                        Text(stringResource(R.string.focus_usage_period_start))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(UsagePeriod(start, name.trim(), pause, idle, requireFocus))
                onClose()
            }) { Text(stringResource(R.string.focus_usage_period_save)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(cancel) } },
    )
    if (boundaryEditor) {
        BoundaryDialog(
            title = R.string.focus_usage_period_start,
            initial = start,
            allowed = minStart until end,
            confirm = R.string.focus_usage_period_apply_time,
            onClose = { boundaryEditor = false },
        ) {
            boundaryEditor = false
            start = it
        }
    }
}

@Composable
private fun MergeDialog(left: String, right: String, onClose: () -> Unit, onMerge: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 380.dp).fillMaxWidth(),
        title = { Text(stringResource(R.string.focus_usage_period_merge)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.focus_usage_period_merge_ranges, left, right))
                QuietText(stringResource(R.string.focus_usage_period_merge_summary))
            }
        },
        confirmButton = {
            Button(onClick = onMerge) { Text(stringResource(R.string.focus_usage_period_merge)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.focus_usage_period_cancel)) } },
    )
}

@Composable
private fun BoundaryDialog(
    @StringRes title: Int,
    initial: Int,
    allowed: IntRange,
    @StringRes confirm: Int,
    onClose: () -> Unit,
    onPick: (Int) -> Unit,
) {
    var hour by rememberSaveable(title, initial) { mutableStateOf((initial / 60).toString().padStart(2, '0')) }
    var minute by rememberSaveable(title, initial) { mutableStateOf((initial % 60).toString().padStart(2, '0')) }
    val hours = hour.toIntOrNull()
    val minutes = minute.toIntOrNull()
    val time = if (hours != null && hours in 0..23 && minutes != null && minutes in 0..59) hours * 60 + minutes else null
    val valid = time != null && time in allowed
    AlertDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 380.dp).fillMaxWidth(),
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    ClockField(hour, R.string.focus_usage_period_hour, Modifier.weight(1f)) { hour = it }
                    Text(":", style = MaterialTheme.typography.titleLarge)
                    ClockField(minute, R.string.focus_usage_period_minute, Modifier.weight(1f)) { minute = it }
                }
                Text(
                    stringResource(R.string.focus_usage_period_invalid_time, clock(allowed.first), clock(allowed.last)),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            Button(enabled = valid, onClick = { time?.let(onPick) }) { Text(stringResource(confirm)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.focus_usage_period_cancel)) } },
    )
}

@Composable
private fun ClockField(value: String, @StringRes label: Int, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { edited -> onChange(edited.filter { it in '0'..'9' }.take(2)) },
        modifier = modifier,
        label = { Text(stringResource(label)) },
        singleLine = true,
        textStyle = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = if (label == R.string.focus_usage_period_hour) ImeAction.Next else ImeAction.Done,
        ),
    )
}

@Composable
private fun IdleMinutesSelector(minutes: Int, onSelect: (Int) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.focus_usage_period_idle_duration), Modifier.weight(1f))
        Box {
            TextButton(onClick = { expanded = true }) {
                Text(stringResource(R.string.focus_minutes, minutes))
                Icon(TekitIcons.ChevronDown, null, Modifier.padding(start = 4.dp).width(20.dp))
            }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }, modifier = Modifier.height(240.dp)) {
                IDLE_MINUTES.forEach { choice ->
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.focus_minutes, choice)) },
                        trailingIcon = if (choice == minutes) ({ Icon(TekitIcons.Check, null) }) else null,
                        onClick = {
                            onSelect(choice)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PeriodSwitch(
    @StringRes label: Int,
    @StringRes summary: Int,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .toggleable(checked, role = Role.Switch, onValueChange = onChecked).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
            QuietText(stringResource(summary))
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun timeRange(start: Int, end: Int) = stringResource(R.string.focus_usage_periods_range, clock(start), clock(end))

@Composable
private fun clock(minute: Int) = stringResource(R.string.focus_clock, minute / 60, minute % 60)
