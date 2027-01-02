package app.tekit.focus

import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.R
import app.tekit.TekitAccessibilityService
import app.tekit.ui.TekitIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FocusDashboard(store: FocusStore, sites: FocusSiteStore) {
    val record by store.records.collectAsStateWithLifecycle()
    val observedConnected by TekitAccessibilityService.connected.collectAsStateWithLifecycle()
    val connected = observedConnected || TekitAccessibilityService.isConnected()
    var week by rememberSaveable { mutableStateOf(false) }
    var daysAgo by rememberSaveable { mutableIntStateOf(0) }
    var clear by rememberSaveable { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(15_000)
            value = System.currentTimeMillis()
        }
    }
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val date = today.minusDays(daysAgo.toLong())
    val from = (if (week) today.minusDays(6) else today).focusStart(zone)
    val usage = remember(record.usage, from, now) {
        record.usage.filter { overlap(it.start, it.end, from, now) > 0 }
    }
    val focusTime = remember(record.sessions, from, now) {
        record.sessions.sumOf { overlap(it.start, it.end, from, now) }
    }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 980.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                FocusCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.focus_enable), style = MaterialTheme.typography.titleMedium)
                            QuietText(stringResource(R.string.focus_enable_summary))
                        }
                        Switch(checked = record.enabled, onCheckedChange = store::setEnabled)
                    }
                    if (record.enabled && !connected) {
                        Text(
                            stringResource(R.string.focus_service_off),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (record.enabled || record.usage.isNotEmpty() || record.sessions.isNotEmpty()) {
                    SingleChoiceSegmentedButtonRow(Modifier.widthIn(max = 320.dp).fillMaxWidth()) {
                        SegmentedButton(
                            selected = !week,
                            onClick = {
                                week = false
                                daysAgo = 0
                            },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                        ) {
                            Text(stringResource(R.string.focus_today))
                        }
                        SegmentedButton(
                            selected = week,
                            onClick = { week = true },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                        ) {
                            Text(stringResource(R.string.focus_week))
                        }
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        if (maxWidth >= 640.dp) {
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                FocusCard(Modifier.weight(1.2f), emphasis = true) {
                                    UsageChart(usage, record.sessions, now, today, zone, week, focusTime)
                                }
                                FocusCard(Modifier.weight(1f)) { AppUsage(usage, from, now, sites) }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                FocusCard(emphasis = true) {
                                    UsageChart(usage, record.sessions, now, today, zone, week, focusTime)
                                }
                                FocusCard { AppUsage(usage, from, now, sites) }
                            }
                        }
                    }
                    if (week) {
                        FocusCard {
                            DashboardHeading(TekitIcons.History, R.string.focus_timeline)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                (6 downTo 0).forEach { offset ->
                                    FilterChip(selected = daysAgo == offset, onClick = { daysAgo = offset }, label = {
                                        Text(today.minusDays(offset.toLong()).format(DateTimeFormatter.ofPattern("M/d")))
                                    })
                                }
                            }
                            FocusTimeline(record, date.focusStart(zone), date.plusDays(1).focusStart(zone), now, zone)
                        }
                    }
                }
                if (record.usage.isNotEmpty() || record.sessions.isNotEmpty()) {
                    TextButton(onClick = { clear = true }) {
                        Icon(TekitIcons.Delete, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.focus_clear), Modifier.padding(start = 6.dp))
                    }
                }
            }
        }
    }
    if (clear) {
        AlertDialog(
            onDismissRequest = { clear = false },
            title = { Text(stringResource(R.string.focus_clear)) },
            text = { Text(stringResource(R.string.focus_clear_summary)) },
            confirmButton = {
                TextButton(onClick = {
                    val clearedAt = System.currentTimeMillis()
                    store.clearHistory(clearedAt)
                    sites.clearHistory(clearedAt)
                    clear = false
                }) {
                    Text(stringResource(R.string.focus_clear_confirm))
                }
            },
            dismissButton = { TextButton(onClick = { clear = false }) { Text(stringResource(R.string.focus_back)) } },
        )
    }
}

@Composable
private fun FocusCard(modifier: Modifier = Modifier, emphasis: Boolean = false, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().background(
            if (emphasis) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLow,
            RoundedCornerShape(20.dp),
        ).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UsageChart(
    usage: List<AppUse>,
    sessions: List<FocusSession>,
    until: Long,
    today: LocalDate,
    zone: ZoneId,
    week: Boolean,
    focusTime: Long,
) {
    val boundaries = remember(today, zone, week) {
        if (week) {
            (6 downTo -1).map { today.minusDays(it.toLong()).focusStart(zone) }
        } else {
            val end = today.plusDays(1).atStartOfDay(zone)
            generateSequence(today.atStartOfDay(zone)) { it.plusHours(1).takeIf { hour -> hour < end } }
                .map { it.toInstant().toEpochMilli() }.toList() + end.toInstant().toEpochMilli()
        }
    }
    val buckets = remember(boundaries, usage, sessions, until) { focusUsageBuckets(boundaries, until, usage, sessions) }
    val total = buckets.sumOf { it.total }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DashboardMetric(R.string.focus_usage, total)
        DashboardMetric(R.string.focus_session_time, focusTime)
    }
    if (total == 0L) {
        QuietText(stringResource(R.string.focus_empty_usage))
        return
    }
    val scale = maxOf(buckets.maxOf { it.total }, MINUTE_MS * if (week) 60 else 15).toFloat()
    val grid = MaterialTheme.colorScheme.outlineVariant
    val outsideColor = MaterialTheme.colorScheme.outline
    val intents = FocusIntent.entries.filter { intent -> buckets.any { intent in it.byIntent } }
    Canvas(Modifier.fillMaxWidth().height(112.dp)) {
        for (line in 0..3) {
            val y = size.height * line / 3
            drawLine(grid, Offset(0f, y), Offset(size.width, y))
        }
        val step = size.width / buckets.size
        val path = Path()
        buckets.forEachIndexed { index, bucket ->
            val elapsed = bucket.total
            if (elapsed <= 0) return@forEachIndexed
            val height = (size.height * elapsed / scale).coerceAtLeast(2.dp.toPx())
            val left = (index + 0.12f) * step
            val width = step * 0.76f
            path.reset()
            val bounds = Rect(left, size.height - height, left + width, size.height)
            path.addRoundRect(RoundRect(bounds, CornerRadius(2.dp.toPx())))
            clipPath(path) {
                var bottom = size.height
                for (intent in intents) {
                    val duration = bucket.byIntent[intent] ?: continue
                    val segment = height * duration / elapsed
                    bottom -= segment
                    drawRect(intent.color, Offset(left, bottom), Size(width, segment))
                }
                if (bucket.outsideFocus > 0) {
                    val top = size.height - height
                    drawRect(outsideColor, Offset(left, top), Size(width, bottom - top))
                }
            }
        }
    }
    val labels = if (week) {
        val format = DateTimeFormatter.ofPattern("M/d")
        listOf(today.minusDays(6), today.minusDays(3), today).map { it.format(format) }
    } else listOf("00:00", "12:00", "24:00")
    TimeAxisLabels(labels)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        intents.forEach { intent ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FocusDot(intent.color)
                QuietText(intent.label())
            }
        }
        if (buckets.any { it.outsideFocus > 0 }) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FocusDot(outsideColor)
                QuietText(stringResource(R.string.focus_outside_session))
            }
        }
    }
}

@Composable
private fun TimeAxisLabels(labels: List<String>) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            labels.forEach { QuietText(it) }
        }
    }
}

@Composable
private fun DashboardMetric(@StringRes label: Int, duration: Long) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        QuietText(stringResource(label))
        Text(focusDuration(duration), style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
private fun DashboardHeading(icon: ImageVector, @StringRes title: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun AppUsage(usage: List<AppUse>, from: Long, until: Long, sites: FocusSiteStore) {
    val context = LocalContext.current
    val siteVersion by sites.updates.collectAsStateWithLifecycle()
    val visits by produceState(emptyList<SiteVisit>(), siteVersion, from) {
        value = withContext(Dispatchers.IO) { runCatching { sites.visits(from, Long.MAX_VALUE) }.getOrDefault(emptyList()) }
    }
    val attribution = remember(usage, visits, from, until) { attributeBrowser(usage, visits, from, until) }
    val totals = remember(usage, attribution, from, until) {
        buildList {
            usage.filterNot { it.packageName == CHROMIUM_PACKAGE }.groupBy { it.packageName }.forEach { (pkg, periods) ->
                add(UsageRow(pkg, periods.sumOf { overlap(it.start, it.end, from, until) }))
            }
            if (attribution.remainder > 0) add(UsageRow(CHROMIUM_PACKAGE, attribution.remainder))
            attribution.sites.forEach { (host, elapsed) -> add(UsageRow(host, elapsed, site = true)) }
        }.sortedByDescending { it.elapsed }
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val title = if (attribution.sites.isEmpty()) R.string.focus_apps_usage else R.string.focus_apps_sites_usage
    DashboardHeading(TekitIcons.Apps, title)
    if (totals.isEmpty()) QuietText(stringResource(R.string.focus_empty_usage))
    val totalTime = totals.sumOf { it.elapsed }.coerceAtLeast(1)
    (if (expanded) totals else totals.take(4)).forEach { (key, elapsed, site) ->
        key(key, site) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (site) SiteIcon(key, sites, siteVersion) else AppIcon(key)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val label = when {
                            site -> key
                            key == CHROMIUM_PACKAGE -> stringResource(R.string.focus_chromium)
                            else -> remember(context, key) { focusAppLabel(context, key) }
                        }
                        Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        QuietText(focusDuration(elapsed))
                    }
                    LinearProgressIndicator(
                        progress = { elapsed.toFloat() / totalTime },
                        modifier = Modifier.fillMaxWidth().height(4.dp),
                        trackColor = MaterialTheme.colorScheme.outlineVariant,
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                    )
                }
            }
        }
    }
    if (totals.size > 4) TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(if (expanded) R.string.focus_show_less else R.string.focus_show_all))
    }
}

private data class UsageRow(val key: String, val elapsed: Long, val site: Boolean = false)

@Composable
private fun AppIcon(packageName: String) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, context, packageName) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(packageName).toBitmap(64, 64).asImageBitmap() }.getOrNull()
        }
    }
    UsageIcon(bitmap, TekitIcons.Package)
}

@Composable
private fun SiteIcon(host: String, sites: FocusSiteStore, version: Long) {
    val bitmap by produceState<ImageBitmap?>(null, host, version) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                sites.icon(host)?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
            }.getOrNull()
        }
    }
    UsageIcon(bitmap, TekitIcons.Network)
}

@Composable
private fun UsageIcon(icon: ImageBitmap?, fallback: ImageVector) {
    if (icon == null) {
        Icon(fallback, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Image(icon, null, Modifier.size(26.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FocusTimeline(record: FocusRecord, from: Long, until: Long, now: Long, zone: ZoneId) {
    val context = LocalContext.current
    val sessions = record.sessions.filter { overlap(it.start, it.end, from, minOf(now, until)) > 0 }
    if (sessions.isEmpty()) {
        QuietText(stringResource(R.string.focus_empty_sessions))
        return
    }
    var index by rememberSaveable(from) { mutableIntStateOf(-1) }
    val selected = sessions.getOrNull(index) ?: sessions.last()
    val primary = MaterialTheme.colorScheme.onSurface
    val track = MaterialTheme.colorScheme.outlineVariant
    val axis = (until - from).toFloat()
    val format = DateTimeFormatter.ofPattern("HH:mm")
    fun time(value: Long) = Instant.ofEpochMilli(value).atZone(zone).format(format)

    Canvas(
        Modifier.fillMaxWidth().height(42.dp).pointerInput(sessions, from, until, now) {
            detectTapGestures { tap ->
                val time = from + (tap.x / size.width * axis).toLong()
                index = sessions.indices.minByOrNull { i ->
                    val session = sessions[i]
                    kotlin.math.abs(time - time.coerceIn(maxOf(from, session.start), minOf(until, now, session.end)))
                } ?: -1
            }
        },
    ) {
        fun x(time: Long) = size.width * ((time.coerceIn(from, until) - from) / axis)
        drawLine(track, Offset(0f, size.height / 2), Offset(size.width, size.height / 2))
        sessions.zipWithNext().forEach { (first, second) ->
            if (second.start - first.end >= 30 * MINUTE_MS) {
                val at = x(first.end + (second.start - first.end) / 2)
                drawLine(track, Offset(at, 8.dp.toPx()), Offset(at, size.height - 8.dp.toPx()), 1.dp.toPx())
            }
        }
        sessions.forEach { session ->
            val left = x(session.start)
            val width = (x(minOf(session.end, now)) - left).coerceAtLeast(2.dp.toPx()).coerceAtMost(size.width - left)
            val height = if (selected == session) 22.dp else 14.dp
            val top = (size.height - height.toPx()) / 2
            drawRoundRect(session.intent.color, Offset(left, top), Size(width, height.toPx()), CornerRadius(3.dp.toPx()))
            if (selected == session) {
                drawLine(primary, Offset(left, size.height - 2.dp.toPx()), Offset(left + width, size.height - 2.dp.toPx()))
            }
        }
    }
    TimeAxisLabels(listOf("00:00", time(from + (until - from) / 2), "24:00"))
    val end = minOf(selected.end, now)
    val elapsed = end - selected.start
    Surface(color = selected.intent.color.copy(alpha = 0.13f), shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FocusDot(selected.intent.color)
                Text(selected.intent.label(), style = MaterialTheme.typography.titleMedium)
                QuietText(stringResource(R.string.focus_timeline_range, time(selected.start), time(end)))
            }
            QuietText(stringResource(R.string.focus_timeline_elapsed, focusDuration(elapsed),
                focusDuration(selected.plannedMinutes * MINUTE_MS)))
            val apps = record.usage.groupBy { it.packageName }.mapValues { (_, periods) ->
                periods.sumOf { overlap(it.start, it.end, selected.start, end) }
            }.filterValues { it > 0 }.toList().sortedByDescending { it.second }
            if (apps.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    apps.forEach { (packageName, duration) ->
                        QuietText(stringResource(R.string.focus_legend,
                            remember(packageName) { focusAppLabel(context, packageName) }, focusDuration(duration)))
                    }
                }
            }
        }
    }
    if (sessions.size > 1) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val displayed = sessions.indexOf(selected)
            TextButton(enabled = displayed > 0, onClick = { index = displayed - 1 }) {
                Text(stringResource(R.string.focus_previous_session))
            }
            TextButton(enabled = displayed < sessions.lastIndex, onClick = { index = displayed + 1 }) {
                Text(stringResource(R.string.focus_next_session))
            }
        }
    }
}

@Composable
private fun QuietText(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
