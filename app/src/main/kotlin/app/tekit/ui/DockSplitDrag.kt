package app.tekit.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.tekit.R
import app.tekit.dock.DockDrop
import app.tekit.dock.dockDrop
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.FloatingBounds
import kotlin.math.roundToInt

private const val DROP_ZONE_FRACTION = 0.24f

internal class DockSplitDrag {
    var size = IntSize.Zero
    var windowOrigin = Offset.Zero
    var panelBounds = Rect.Zero
    var item by mutableStateOf<Item?>(null)
        private set
    var lastItem: Item? = null
        private set
    val landscape get() = size.width >= size.height

    data class Item(
        val position: Offset,
        val icon: ImageBitmap?,
        val canFloat: Boolean,
        val cancelArea: Rect,
    )

    fun show(current: Item) {
        lastItem = current
        item = current
    }

    fun hide() {
        item = null
    }

    fun target(item: Item): DockDrop? {
        if (item.cancelArea.contains(item.position)) return null
        return dockDrop(item.position.x, item.position.y, FloatingBounds(0, 0, size.width, size.height), item.canFloat)
    }
}

/** The launch gesture has a cancel area around its original tile. */
internal fun dockDropCancelArea(panel: Rect, tile: Rect, padding: Float): Rect =
    tile.inflate(padding).intersect(panel).takeUnless { it.isEmpty } ?: tile

@Composable
internal fun dockSplitGesture(
    drag: DockSplitDrag,
    icon: ImageBitmap?,
    onMenu: () -> Unit,
    onDrop: (DockSplitSide) -> Unit,
    onFloat: (() -> Unit)? = null,
): Modifier {
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val currentMenu by rememberUpdatedState(onMenu)
    val currentDrop by rememberUpdatedState(onDrop)
    val currentFloat by rememberUpdatedState(onFloat)
    val currentIcon by rememberUpdatedState(icon)
    return Modifier
        .onGloballyPositioned { coordinates = it }
        .semantics { onLongClick { currentMenu(); true } }
        .pointerInput(drag) {
            var ownsDrag = false
            try {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    val layout = coordinates?.takeIf { it.isAttached } ?: return@awaitEachGesture
                    val origin = drag.windowOrigin
                    val cancelArea = dockDropCancelArea(
                        drag.panelBounds.translate(-origin), layout.boundsInWindow().translate(-origin), 12.dp.toPx(),
                    )
                    val heldPosition = layout.localToWindow(held.position) - origin
                    var item: DockSplitDrag.Item? = null
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == held.id } ?: break
                        if (!layout.isAttached) break
                        val position = layout.localToWindow(change.position) - origin
                        if (!change.pressed) {
                            change.consume()
                            if (item != null) {
                                when (drag.target(item.copy(position = position))) {
                                    DockDrop.SPLIT_START -> currentDrop(DockSplitSide.START)
                                    DockDrop.SPLIT_END -> currentDrop(DockSplitSide.END)
                                    DockDrop.FLOAT -> currentFloat?.invoke()
                                    null -> Unit
                                }
                            } else currentMenu()
                            break
                        }
                        change.consume()
                        if (item != null || (position - heldPosition).getDistance() > viewConfiguration.touchSlop) {
                            item = DockSplitDrag.Item(position, currentIcon, currentFloat != null, cancelArea)
                            ownsDrag = true
                            drag.show(item)
                        }
                    }
                    if (ownsDrag) drag.hide()
                    ownsDrag = false
                }
            } finally {
                if (ownsDrag) drag.hide()
            }
        }
}

@Composable
internal fun BoxScope.DockSplitTargets(drag: DockSplitDrag) {
    val item = drag.item ?: drag.lastItem ?: return
    val area = item.cancelArea
    val cutout = remember(area) {
        if (area.isEmpty) Modifier else Modifier.drawWithCache {
            val path = Path().apply { addRoundRect(RoundRect(area, CornerRadius(16.dp.toPx()))) }
            onDrawWithContent { clipPath(path, ClipOp.Difference) { this@onDrawWithContent.drawContent() } }
        }
    }
    AnimatedVisibility(
        visible = drag.item != null,
        modifier = Modifier.matchParentSize(),
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(120)),
    ) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().then(cutout)) {
                DockDropZones(drag, item, drag.item?.let(drag::target))
            }
            val radius = with(LocalDensity.current) { 26.dp.toPx() }
            item.icon?.let {
                Image(
                    it,
                    contentDescription = null,
                    modifier = Modifier
                        .offset { IntOffset((item.position.x - radius).roundToInt(), (item.position.y - radius).roundToInt()) }
                        .size(52.dp)
                        .clip(RoundedCornerShape(12.dp)),
                )
            }
        }
    }
}

@Composable
private fun BoxScope.DockDropZones(drag: DockSplitDrag, item: DockSplitDrag.Item, selected: DockDrop?) {
    val landscape = drag.landscape
    val screen = Rect(0f, 0f, drag.size.width.toFloat(), drag.size.height.toFloat())
    val extent = (if (landscape) screen.width else screen.height) * DROP_ZONE_FRACTION
    val active = MaterialTheme.colorScheme.primaryContainer
    val idle = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    for (side in DockSplitSide.entries) {
        val start = side == DockSplitSide.START
        val alignment = when {
            landscape -> if (start) Alignment.CenterStart else Alignment.CenterEnd
            else -> if (start) Alignment.TopCenter else Alignment.BottomCenter
        }
        val shape = RoundedCornerShape(24.dp)
        val target = if (start) DockDrop.SPLIT_START else DockDrop.SPLIT_END
        val bounds = if (landscape) {
            if (start) screen.copy(right = extent) else screen.copy(left = screen.right - extent)
        } else {
            if (start) screen.copy(bottom = extent) else screen.copy(top = screen.bottom - extent)
        }
        val background by animateColorAsState(if (target == selected) active else idle, tween(120), label = "split target")
        Box(
            Modifier
                .align(alignment)
                .then(
                    if (landscape) Modifier.fillMaxWidth(DROP_ZONE_FRACTION).fillMaxHeight()
                    else Modifier.fillMaxWidth().fillMaxHeight(DROP_ZONE_FRACTION),
                )
                .padding(12.dp)
                .clip(shape)
                .background(background),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.dock_split),
                modifier = Modifier.absoluteOffset { dockCueOffset(bounds, item.cancelArea, landscape, 24.dp.toPx()) },
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
    if (item.canFloat) {
        val center = 1f - DROP_ZONE_FRACTION * 2
        val size = if (landscape) Modifier.fillMaxWidth(center).fillMaxHeight()
            else Modifier.fillMaxWidth().fillMaxHeight(center)
        val bounds = if (landscape) screen.copy(left = extent, right = screen.right - extent)
            else screen.copy(top = extent, bottom = screen.bottom - extent)
        val background by animateColorAsState(if (selected == DockDrop.FLOAT) active else idle, tween(120), label = "float target")
        Column(
            Modifier.align(Alignment.Center).then(size).padding(12.dp).background(background, RoundedCornerShape(24.dp))
                .absoluteOffset { dockCueOffset(bounds, item.cancelArea, landscape, 44.dp.toPx()) },
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(TekitIcons.Floating, contentDescription = null, modifier = Modifier.size(40.dp))
            Text(stringResource(R.string.floating_title), style = MaterialTheme.typography.titleLarge)
        }
    }
}

private fun dockCueOffset(zone: Rect, hole: Rect, landscape: Boolean, margin: Float): IntOffset {
    val avoidance = hole.inflate(margin)
    if (hole.isEmpty || !avoidance.contains(zone.center)) return IntOffset.Zero
    return if (landscape) {
        val inset = minOf(margin, zone.height / 2)
        val y = if (avoidance.top - zone.top >= zone.bottom - avoidance.bottom) avoidance.top else avoidance.bottom
        IntOffset(0, (y.coerceIn(zone.top + inset, zone.bottom - inset) - zone.center.y).roundToInt())
    } else {
        val inset = minOf(margin, zone.width / 2)
        val x = if (avoidance.left - zone.left >= zone.right - avoidance.right) avoidance.left else avoidance.right
        IntOffset((x.coerceIn(zone.left + inset, zone.right - inset) - zone.center.x).roundToInt(), 0)
    }
}
