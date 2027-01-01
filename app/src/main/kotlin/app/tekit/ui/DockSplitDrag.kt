package app.tekit.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.tekit.R
import app.tekit.dock.splitTarget
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.FloatingBounds
import kotlin.math.roundToInt

private const val DROP_ZONE_FRACTION = 0.24f

internal class DockSplitDrag {
    var size = IntSize.Zero
    var item by mutableStateOf<Item?>(null)
    val landscape get() = size.width >= size.height

    data class Item(val position: Offset, val icon: ImageBitmap?)

    fun target(position: Offset): DockSplitSide? =
        splitTarget(position.x, position.y, FloatingBounds(0, 0, size.width, size.height), includeCenter = true)

    fun isCenter(position: Offset): Boolean {
        val ratio = if (landscape) position.x / size.width else position.y / size.height
        return ratio in DROP_ZONE_FRACTION..(1f - DROP_ZONE_FRACTION)
    }
}

@Composable
internal fun dockSplitGesture(
    drag: DockSplitDrag,
    icon: ImageBitmap?,
    onMenu: () -> Unit,
    onDrop: (DockSplitSide) -> Unit,
): Modifier {
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val currentMenu by rememberUpdatedState(onMenu)
    val currentDrop by rememberUpdatedState(onDrop)
    val currentIcon by rememberUpdatedState(icon)
    return Modifier
        .onGloballyPositioned { coordinates = it }
        .semantics { onLongClick { currentMenu(); true } }
        .pointerInput(drag) {
            try {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    var moved = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == held.id } ?: break
                        val layout = coordinates?.takeIf { it.isAttached } ?: break
                        val position = layout.localToWindow(change.position)
                        if (!change.pressed) {
                            change.consume()
                            if (moved) drag.target(position)?.let(currentDrop) else currentMenu()
                            break
                        }
                        if ((change.position - held.position).getDistance() > viewConfiguration.touchSlop) moved = true
                        change.consume()
                        if (moved) drag.item = DockSplitDrag.Item(position, currentIcon)
                    }
                    drag.item = null
                }
            } finally {
                drag.item = null
            }
        }
}

@Composable
internal fun BoxScope.DockSplitTargets(drag: DockSplitDrag) {
    val item = drag.item ?: return
    val selected = drag.target(item.position)
    val center = drag.isCenter(item.position)
    for (side in DockSplitSide.entries) {
        val start = side == DockSplitSide.START
        val alignment = when {
            drag.landscape -> if (start) Alignment.CenterStart else Alignment.CenterEnd
            else -> if (start) Alignment.TopCenter else Alignment.BottomCenter
        }
        val shape = RoundedCornerShape(24.dp)
        val background = if (side == selected && !center) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
        Box(
            Modifier
                .align(alignment)
                .then(
                    if (drag.landscape) Modifier.fillMaxWidth(DROP_ZONE_FRACTION).fillMaxHeight()
                    else Modifier.fillMaxWidth().fillMaxHeight(DROP_ZONE_FRACTION),
                )
                .padding(12.dp)
                .clip(shape)
                .background(background),
            contentAlignment = Alignment.Center,
        ) {
            Text(stringResource(R.string.dock_split), style = MaterialTheme.typography.titleMedium)
        }
    }
    if (center && selected != null) {
        Text(
            stringResource(R.string.dock_split),
            Modifier.align(Alignment.Center)
                .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(20.dp))
                .padding(horizontal = 22.dp, vertical = 12.dp),
            style = MaterialTheme.typography.titleMedium,
        )
    }
    val radiusPx = with(LocalDensity.current) { 26.dp.toPx() }
    item.icon?.let {
        Image(
            it,
            contentDescription = null,
            modifier = Modifier
                .offset {
                    IntOffset((item.position.x - radiusPx).roundToInt(), (item.position.y - radiusPx).roundToInt())
                }
                .size(52.dp)
                .clip(RoundedCornerShape(12.dp)),
        )
    }
}
