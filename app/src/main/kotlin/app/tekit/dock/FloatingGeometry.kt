package app.tekit.dock

import androidx.compose.ui.geometry.Offset
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.FloatingBounds
import app.tekit.protocol.FloatingLaunchLayout
import app.tekit.protocol.FloatingOrientation
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class FloatingEdge { LEFT, RIGHT }

internal enum class FloatingResizeEdge(val horizontal: Int, val bottom: Boolean) {
    LEFT(-1, false), RIGHT(1, false), BOTTOM(0, true), BOTTOM_LEFT(-1, true), BOTTOM_RIGHT(1, true),
}

internal fun FloatingBounds.fitInside(area: FloatingBounds): FloatingBounds {
    val w = width.coerceIn(1, area.width)
    val h = height.coerceIn(1, area.height)
    val x = left.coerceIn(area.left, area.right - w)
    val y = top.coerceIn(area.top, area.bottom - h)
    return FloatingBounds(x, y, x + w, y + h)
}

internal fun FloatingBounds.offsetBy(x: Int, y: Int) = FloatingBounds(left + x, top + y, right + x, bottom + y)

internal fun FloatingBounds.outset(padding: Int) =
    FloatingBounds(left - padding, top - padding, right + padding, bottom + padding)

internal data class FloatingPlacement(
    val viewport: FloatingBounds,
    val visibleBottom: Int,
    val bodyPan: Int,
    val keyboardTop: Int? = null,
) {
    val exposed: Boolean get() = visibleBottom > viewport.top
    val window: FloatingBounds get() = viewport.copy(bottom = visibleBottom.coerceAtLeast(viewport.top + 1))
}

internal fun FloatingBounds.placeWithKeyboard(
    area: FloatingBounds, keyboardTop: Int?, editorBottom: Int?, caption: Int, margin: Int,
): FloatingPlacement {
    if (keyboardTop == null || bottom <= keyboardTop) return FloatingPlacement(this, bottom, 0, keyboardTop)
    val overlap = editorBottom?.let { (top + caption + it + margin - keyboardTop).coerceAtLeast(0) } ?: 0
    val revealBody = (top + caption + margin - keyboardTop).coerceAtLeast(0)
    val shift = minOf(overlap, revealBody, (top - area.top).coerceAtLeast(0))
    val viewport = offsetBy(0, -shift)
    val pan = minOf(overlap - shift, (viewport.bottom - keyboardTop).coerceAtLeast(0))
    return FloatingPlacement(viewport, minOf(viewport.bottom, keyboardTop), pan, keyboardTop)
}

internal fun FloatingPlacement.resizeRegions(
    area: FloatingBounds, caption: Int, inset: Int, cornerInset: Int,
): Map<FloatingResizeEdge, FloatingBounds> {
    val window = window
    val contentTop = window.top + caption
    val availableInset = minOf(window.width / 2, window.bottom - contentTop)
    val inside = minOf(inset, availableInset)
    if (inside <= 0) return emptyMap()
    val outside = inside * 2
    val hasBottom = window.bottom == viewport.bottom
    val cornerInside = minOf(cornerInset, availableInset)
    val sideBottom = if (hasBottom) window.bottom - cornerInside else window.bottom
    val limit = minOf(area.bottom, keyboardTop ?: area.bottom)
    val leftOuter = maxOf(area.left, window.left - outside)
    val rightOuter = minOf(area.right, window.right + outside)
    val leftInner = window.left + inside
    val rightInner = window.right - inside
    return buildMap {
        if (contentTop < sideBottom) {
            put(FloatingResizeEdge.LEFT, FloatingBounds(leftOuter, contentTop, leftInner, sideBottom))
            put(FloatingResizeEdge.RIGHT, FloatingBounds(rightInner, contentTop, rightOuter, sideBottom))
        }
        if (hasBottom) {
            val cornerOutside = cornerInside * 2
            val cornerBottom = minOf(limit, window.bottom + cornerOutside)
            val cornerLeft = window.left + cornerInside
            val cornerRight = window.right - cornerInside
            put(FloatingResizeEdge.BOTTOM_LEFT, FloatingBounds(
                maxOf(area.left, window.left - cornerOutside), sideBottom, cornerLeft, cornerBottom,
            ))
            if (cornerLeft < cornerRight) {
                put(FloatingResizeEdge.BOTTOM, FloatingBounds(
                    cornerLeft, window.bottom - inside, cornerRight, minOf(limit, window.bottom + outside),
                ))
            }
            put(FloatingResizeEdge.BOTTOM_RIGHT, FloatingBounds(
                cornerRight, sideBottom, minOf(area.right, window.right + cornerOutside), cornerBottom,
            ))
        }
    }
}

internal fun FloatingBounds.resizeInside(
    area: FloatingBounds,
    dx: Int,
    dy: Int,
    minWidth: Int,
    minHeight: Int,
    edge: FloatingResizeEdge = FloatingResizeEdge.BOTTOM_RIGHT,
    caption: Int = 0,
    fixedAspect: Boolean = false,
    orientation: FloatingOrientation? = null,
): FloatingBounds {
    val maxWidth = when (edge.horizontal) {
        -1 -> right - area.left
        1 -> area.right - left
        else -> area.width
    }
    val maxHeight = area.bottom - top
    val widthDelta = dx * edge.horizontal
    val heightDelta = if (edge.bottom) dy else 0
    fun fromSize(width: Int, height: Int): FloatingBounds {
        val anchoredLeft = when (edge.horizontal) {
            -1 -> right - width
            1 -> left
            else -> (left + (this.width - width) / 2).coerceIn(area.left, area.right - width)
        }
        return FloatingBounds(anchoredLeft, top, anchoredLeft + width, top + height)
    }
    if (fixedAspect && height > caption && maxHeight > caption) {
        val bodyHeight = (height - caption).toDouble()
        val bodyWidth = width.toDouble()
        val maxScale = minOf(maxWidth / bodyWidth, (maxHeight - caption) / bodyHeight)
        val minScale = maxOf(minWidth / bodyWidth, (minHeight - caption) / bodyHeight).coerceAtMost(maxScale)
        val scale = when {
            edge.horizontal == 0 -> 1.0 + heightDelta / bodyHeight
            !edge.bottom -> 1.0 + widthDelta / bodyWidth
            else -> 1.0 + (widthDelta * bodyWidth + heightDelta * bodyHeight) /
                (bodyWidth * bodyWidth + bodyHeight * bodyHeight)
        }.coerceIn(minScale, maxScale)
        return fromSize((bodyWidth * scale).roundToInt(), caption + (bodyHeight * scale).roundToInt())
    }
    var w = if (edge.horizontal == 0) width else (width + widthDelta).coerceIn(minWidth.coerceAtMost(maxWidth), maxWidth)
    var h = if (!edge.bottom) height else (height + heightDelta).coerceIn(minHeight.coerceAtMost(maxHeight), maxHeight)
    when (orientation) {
        FloatingOrientation.LANDSCAPE -> if (!edge.bottom) w = maxOf(w, (h - caption).coerceAtMost(maxWidth))
            else h = minOf(h, w + caption)
        FloatingOrientation.PORTRAIT -> if (edge.horizontal == 0) h = maxOf(h, (w + caption).coerceAtMost(maxHeight))
            else w = minOf(w, (h - caption).coerceAtLeast(1))
        null -> Unit
    }
    return fromSize(w, h)
}

internal fun FloatingBounds.edgeShelf(edge: FloatingEdge, centerY: Float, side: Int, count: Int): FloatingBounds {
    val x = if (edge == FloatingEdge.LEFT) left else right - side
    val height = (side * count).coerceAtMost(this.height)
    val y = (centerY - height / 2f).roundToInt().coerceIn(top, bottom - height)
    return FloatingBounds(x, y, x + side, y + height)
}
internal fun FloatingBounds.centered(width: Int, height: Int): FloatingBounds {
    val x = left + (this.width - width) / 2
    val y = top + (this.height - height) / 2
    return FloatingBounds(x, y, x + width, y + height).fitInside(this)
}

internal fun FloatingBounds.initialFloat(layout: FloatingLaunchLayout, caption: Int): FloatingBounds {
    val matchesAxis = when (layout.orientation) {
        FloatingOrientation.LANDSCAPE -> layout.width > layout.height
        FloatingOrientation.PORTRAIT -> layout.height > layout.width
        null -> true
    }
    val ratio = if (layout.width > 0 && layout.height > 0 && matchesAxis) layout.width.toDouble() / layout.height
        else if (layout.orientation == FloatingOrientation.LANDSCAPE) 16.0 / 9
        else if (layout.orientation == FloatingOrientation.PORTRAIT) 9.0 / 16
        else 4.0 / 3
    val limitWidth = (width * 0.65f).roundToInt().coerceAtLeast(1)
    val limitHeight = ((height * 0.70f).roundToInt() - caption).coerceAtLeast(1)
    val bodyWidth = minOf(limitWidth, (limitHeight * ratio).roundToInt().coerceAtLeast(1))
    val bodyHeight = (bodyWidth / ratio).roundToInt().coerceIn(1, limitHeight)
    return centered(bodyWidth, bodyHeight + caption)
}

internal fun FloatingBounds.interpolate(to: FloatingBounds, progress: Float): FloatingBounds {
    fun mix(a: Int, b: Int) = (a + (b - a) * progress).roundToInt()
    return FloatingBounds(mix(left, to.left), mix(top, to.top), mix(right, to.right), mix(bottom, to.bottom))
}

internal enum class DockDrop { SPLIT_START, FLOAT, SPLIT_END }

internal fun dockDrop(x: Float, y: Float, area: FloatingBounds, canFloat: Boolean): DockDrop? {
    if (x !in area.left.toFloat()..area.right.toFloat() || y !in area.top.toFloat()..area.bottom.toFloat() ||
        area.width <= 0 || area.height <= 0) return null
    val along = if (area.width >= area.height) (x - area.left) / area.width else (y - area.top) / area.height
    return when {
        along <= 0.24f -> DockDrop.SPLIT_START
        along >= 0.76f -> DockDrop.SPLIT_END
        canFloat -> DockDrop.FLOAT
        else -> null
    }
}

internal enum class FloatingDrop(val splitSide: DockSplitSide? = null) {
    SPLIT_START(DockSplitSide.START), SPLIT_END(DockSplitSide.END), MAXIMIZE,
}

internal data class FloatingDropIntent(val target: FloatingDrop, val progress: Float) {
    val armed: Boolean get() = progress >= 1f
}

internal class FloatingDropZones(private val area: FloatingBounds, stripWidth: Int, stripHeight: Int,
                                 private val minimumTravel: Float, private val verticalTravel: Float,
                                 private val maxProjection: Float) {
    private val width = stripWidth.coerceIn(1, area.width)
    private val height = stripHeight.coerceIn(1, area.height)
    private val top = area.top + (area.height - height) / 2
    val start = FloatingBounds(area.left, top, area.left + width, top + height)
    val end = FloatingBounds(area.right - width, top, area.right, top + height)

    fun intention(origin: Offset, pointer: Offset, velocity: Offset, window: FloatingBounds? = null): FloatingDropIntent? {
        val delta = pointer - origin
        val x = abs(delta.x)
        val y = abs(delta.y)
        if (x >= minimumTravel && x >= y * DIRECTION_RATIO) {
            val left = delta.x < 0f
            val strip = if (left) start else end
            val pointerDistance = if (pointer.y in strip.top.toFloat()..strip.bottom.toFloat()) {
                if (left) pointer.x - area.left else area.right - pointer.x
            } else Float.POSITIVE_INFINITY
            val windowDistance = if (window != null && window.top < strip.bottom && window.bottom > strip.top) {
                (if (left) window.left - area.left else area.right - window.right).toFloat()
            } else Float.POSITIVE_INFINITY
            val distance = minOf(pointerDistance, windowDistance)
            val approach = width * 2f
            val progress = ((approach + width - distance) / approach).coerceIn(0f, 1f)
            if (progress > 0f) return FloatingDropIntent(if (left) FloatingDrop.SPLIT_START else FloatingDrop.SPLIT_END, progress)
        }
        if (delta.y >= 0f || y < minimumTravel / 2f || y < x * DIRECTION_RATIO) return null
        val available = origin.y - area.top
        val threshold = minOf(verticalTravel, (available * 0.9f).coerceAtLeast(minimumTravel * 1.5f))
        val projected = if (velocity.y * delta.y > 0f && abs(velocity.y) >= abs(velocity.x) * DIRECTION_RATIO) {
            (abs(velocity.y) * FLOATING_PROJECTION_SECONDS).coerceAtMost(maxProjection)
        } else 0f
        val progress = ((y + projected) / threshold).coerceIn(0f, if (y >= minimumTravel) 1f else 0.85f)
        return FloatingDropIntent(FloatingDrop.MAXIMIZE, progress)
    }

    private companion object { const val DIRECTION_RATIO = 1.2f }
}

internal const val FLOATING_PROJECTION_SECONDS = 0.15f

internal fun FloatingBounds.overlaps(other: FloatingBounds): Boolean =
    left < other.right && right > other.left && top < other.bottom && bottom > other.top

internal fun FloatingBounds.contains(other: FloatingBounds): Boolean =
    other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom

internal fun FloatingBounds.fitDisplayOrientation(
    area: FloatingBounds, displayWidth: Int, displayHeight: Int, captionHeight: Int,
): FloatingBounds {
    val heightWithoutCaption = height - captionHeight
    if (heightWithoutCaption <= 0 || area.height <= captionHeight || displayWidth <= 0 || displayHeight <= 0 ||
        displayWidth == displayHeight || width == heightWithoutCaption ||
        (displayWidth > displayHeight) == (width > heightWithoutCaption)) return this
    val factor = minOf(1f, area.width.toFloat() / heightWithoutCaption,
        (area.height - captionHeight).toFloat() / width)
    return copy(right = left + (heightWithoutCaption * factor).roundToInt(),
        bottom = top + (width * factor).roundToInt() + captionHeight).fitInside(area)
}

internal fun FloatingBounds.visiblePieces(covered: List<FloatingBounds>): List<FloatingBounds> =
    covered.fold(listOf(this)) { pieces, cover ->
        pieces.flatMap { piece ->
            if (!piece.overlaps(cover)) return@flatMap listOf(piece)
            val innerTop = maxOf(piece.top, cover.top)
            val innerBottom = minOf(piece.bottom, cover.bottom)
            listOf(
                piece.copy(bottom = innerTop),
                piece.copy(top = innerBottom),
                FloatingBounds(piece.left, innerTop, minOf(piece.right, cover.left), innerBottom),
                FloatingBounds(maxOf(piece.left, cover.right), innerTop, piece.right, innerBottom),
            ).filter { it.width > 0 && it.height > 0 }
        }
    }
