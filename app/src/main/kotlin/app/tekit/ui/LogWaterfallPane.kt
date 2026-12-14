package app.tekit.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tekit.R
import app.tekit.logs.LogBar
import app.tekit.logs.LogEvent
import app.tekit.logs.LogWaterfall
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** The bar colors by [LogEvent.color]; each scheme is stepped for its own surface. */
private val LightEventColors = listOf(
    Color(0xFF257DE0), Color(0xFFF47230), Color(0xFF00B894), Color(0xFFF2A600),
    Color(0xFFEE7FAC), Color(0xFF008A17), Color(0xFF6A4CE2), Color(0xFFEC4647),
)
private val DarkEventColors = listOf(
    Color(0xFF338CED), Color(0xFFE76624), Color(0xFF00A888), Color(0xFFD28E05),
    Color(0xFFE24D8B), Color(0xFF0AAC23), Color(0xFF9887EF), Color(0xFFEB6263),
)

@Composable
internal fun logEventColors(): List<Color> = if (isSystemInDarkTheme()) DarkEventColors else LightEventColors

/** The width of the pane: the lanes alone, or the lanes with room for labels. */
internal fun logWaterfallWidth(
    laneCount: Int,
    labels: Boolean,
): Dp {
    val lanes = (EdgePadding * 2 + LaneWidth * laneCount.coerceIn(1, MAX_FULL_LANES)).coerceAtLeast(MinPaneWidth)
    return if (labels) lanes + LabelWidth else lanes
}

/**
 * The events as vertical bars on the time axis of the log, oldest on top.
 *
 * A node jumps to the line that triggered the event and the rest of a bar to the line at that
 * height. [visible] is the part of the log on screen; the pane follows it.
 */
@Composable
internal fun LogWaterfallPane(
    waterfall: LogWaterfall,
    selected: Long?,
    visible: IntRange,
    labels: Boolean,
    onJump: (index: Int, event: LogEvent?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val colors = logEventColors()
    val scheme = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall
    val clock = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT) }
    val description = stringResource(R.string.logs_waterfall)
    val jump by rememberUpdatedState(onJump)
    // A very long axis is compressed, since a layout cannot grow without limit.
    val unit = minOf(density, MAX_HEIGHT_PX / waterfall.height.coerceAtLeast(1f))
    val padding = VerticalPadding.value * density
    val scroll = rememberScrollState()

    BoxWithConstraints(modifier.semantics { contentDescription = description }) {
        val viewport = constraints.maxHeight
        FollowVisible(scroll, viewport, waterfall, visible, unit, padding)
        val lanesWidth = logWaterfallWidth(waterfall.laneCount, labels = false).value * density
        val lane = (lanesWidth - EdgePadding.value * 2 * density) / waterfall.laneCount.coerceAtLeast(1)
        Box(Modifier.verticalScroll(scroll)) {
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(((waterfall.height * unit + padding * 2) / density).dp)
                    .pointerInput(waterfall, unit) {
                        detectTapGestures { tap ->
                            val hit = hitTest(
                                waterfall = waterfall,
                                x = tap.x - EdgePadding.toPx(),
                                y = (tap.y - padding) / unit,
                                lane = lane,
                                slack = NodeTouch.toPx() / unit,
                            )
                            jump(hit.first, hit.second)
                        }
                    },
            ) {
                val top = (scroll.value - padding) / unit - CULL_MARGIN
                val bottom = (scroll.value + viewport - padding) / unit + CULL_MARGIN
                fun y(offset: Float) = padding + offset * unit

                if (!visible.isEmpty()) {
                    val from = y(waterfall.offsetOf(visible.first))
                    val to = y(waterfall.endOffsetOf(visible.last + 1))
                    val inset = ViewportInset.toPx()
                    drawRoundRect(
                        color = scheme.onSurface.copy(alpha = 0.06f),
                        topLeft = Offset(inset, from),
                        size = Size(size.width - inset * 2, (to - from).coerceAtLeast(MinViewport.toPx())),
                        cornerRadius = CornerRadius(ViewportCorner.toPx()),
                    )
                }
                for (gap in waterfall.gaps) {
                    if (gap.endInclusive < top || gap.start > bottom) continue
                    val middle = y((gap.start + gap.endInclusive) / 2)
                    // Drawn dash by dash: hardware rendering ignores a path effect on lines.
                    val dash = GapDash.toPx()
                    var x = EdgePadding.toPx()
                    while (x < size.width - EdgePadding.toPx()) {
                        drawLine(scheme.outline, Offset(x, middle), Offset(x + dash, middle), 1.dp.toPx())
                        x += dash * 2
                    }
                }
                val shown = waterfall.bars.filter { it.bottom >= top && it.top <= bottom }
                for (bar in shown) {
                    drawBar(
                        bar = bar,
                        color = colors[bar.event.event.color],
                        left = EdgePadding.toPx() + bar.lane * lane,
                        lane = lane,
                        selected = bar.event.event.id == selected,
                        ring = scheme.surface,
                        y = ::y,
                    )
                }
                if (!labels) return@Canvas
                var free = Float.NEGATIVE_INFINITY
                val labelled = shown.filter { it.nodes.isNotEmpty() }.sortedBy { it.nodes.first() }
                for (bar in labelled) {
                    val event = bar.event.event
                    val text = buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = scheme.onSurface,
                                fontWeight = if (event.id == selected) FontWeight.Bold else null,
                            ),
                        ) { append(logReasonLabel(context, event)) }
                        append('\n')
                        append(clock.format(Date(event.nodes.first().time)))
                    }
                    val layout = measurer.measure(
                        text = text,
                        style = labelStyle.copy(color = scheme.onSurfaceVariant),
                        overflow = TextOverflow.Ellipsis,
                        maxLines = 2,
                        constraints = Constraints(maxWidth = (size.width - lanesWidth).roundToInt().coerceAtLeast(0)),
                    )
                    val labelTop = y(bar.nodes.first()) - layout.size.height / 2f
                    if (labelTop < free) continue
                    drawText(layout, topLeft = Offset(lanesWidth, labelTop))
                    free = labelTop + layout.size.height
                }
            }
        }
    }
}

/** Keeps the visible part of the log inside the pane while the log scrolls. */
@Composable
private fun FollowVisible(
    scroll: ScrollState,
    viewport: Int,
    waterfall: LogWaterfall,
    visible: IntRange,
    unit: Float,
    padding: Float,
) {
    LaunchedEffect(visible.first, visible.last, waterfall, viewport) {
        if (visible.isEmpty()) return@LaunchedEffect
        val from = padding + waterfall.offsetOf(visible.first) * unit
        val to = padding + waterfall.endOffsetOf(visible.last + 1) * unit
        if (from >= scroll.value && to <= scroll.value + viewport) return@LaunchedEffect
        scroll.animateScrollTo(((from + to - viewport) / 2).roundToInt().coerceAtLeast(0))
    }
}

/** A thin line with a dot per node; the selected event is a little wider on a tint of its color. */
private fun DrawScope.drawBar(
    bar: LogBar,
    color: Color,
    left: Float,
    lane: Float,
    selected: Boolean,
    ring: Color,
    y: (Float) -> Float,
) {
    val center = left + lane / 2
    val top = y(bar.top)
    val height = y(bar.bottom) - top
    fun stripe(width: Float, fill: Color) = drawRoundRect(
        color = fill,
        topLeft = Offset(center - width / 2, top),
        size = Size(width, height),
        cornerRadius = CornerRadius(width / 2),
    )
    if (selected) stripe(minOf(SelectedTint.toPx(), lane), color.copy(alpha = 0.18f))
    stripe((if (selected) SelectedLine else BarLine).toPx(), color)
    val radius = minOf((if (selected) SelectedNodeRadius else NodeRadius).toPx(), lane / 2)
    for (node in bar.nodes) {
        drawCircle(ring, radius + 2.dp.toPx(), Offset(center, y(node)))
        drawCircle(color, radius, Offset(center, y(node)))
    }
}

/** The line a tap at [x] and [y] leads to, with the event that was hit. */
private fun hitTest(
    waterfall: LogWaterfall,
    x: Float,
    y: Float,
    lane: Float,
    slack: Float,
): Pair<Int, LogEvent?> {
    val column = (x / lane).toInt().takeIf { x >= 0 && it < waterfall.laneCount }
    // Right of the lanes is the label, which belongs to the node beside it.
    val near = waterfall.bars.filter { column == null || it.lane == column }
        .flatMap { bar -> bar.nodes.indices.map { bar to it } }
        .minByOrNull { (bar, node) -> abs(bar.nodes[node] - y) }
    if (near != null && abs(near.first.nodes[near.second] - y) <= slack) {
        return near.first.event.nodes[near.second] to near.first.event.event
    }
    val bar = waterfall.bars.firstOrNull { it.lane == column && y in it.top..it.bottom }
    return waterfall.indexAt(y.coerceIn(0f, waterfall.height)) to bar?.event?.event
}

private val LaneWidth = 18.dp
private val BarLine = 3.dp
private val SelectedLine = 4.dp
private val SelectedTint = 14.dp
private val EdgePadding = 10.dp
private val VerticalPadding = 16.dp
private val MinPaneWidth = 48.dp
private val LabelWidth = 132.dp
private val NodeRadius = 4.5.dp
private val SelectedNodeRadius = 5.5.dp
private val NodeTouch = 14.dp
private val GapDash = 4.dp
private val MinViewport = 6.dp
private val ViewportInset = 4.dp
private val ViewportCorner = 3.dp

/** With more overlapping events than this the lanes become narrower instead of the pane wider. */
private const val MAX_FULL_LANES = 6
private const val MAX_HEIGHT_PX = 200_000f
private const val CULL_MARGIN = 32f
