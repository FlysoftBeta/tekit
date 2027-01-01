package app.tekit.dock

import androidx.compose.ui.geometry.Offset
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.FloatingBounds
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class FloatingCorner(val right: Boolean, val bottom: Boolean) {
    TOP_LEFT(false, false), TOP_RIGHT(true, false), BOTTOM_LEFT(false, true), BOTTOM_RIGHT(true, true),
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

internal data class FloatingPlacement(val viewport: FloatingBounds, val visibleBottom: Int, val bodyPan: Int) {
    val exposed: Boolean get() = visibleBottom > viewport.top
    val window: FloatingBounds get() = viewport.copy(bottom = visibleBottom.coerceAtLeast(viewport.top + 1))
}

internal fun FloatingBounds.placeWithKeyboard(
    area: FloatingBounds, keyboardTop: Int?, editorBottom: Int?, caption: Int, margin: Int,
): FloatingPlacement {
    if (keyboardTop == null || bottom <= keyboardTop) return FloatingPlacement(this, bottom, 0)
    val overlap = editorBottom?.let { (top + caption + it + margin - keyboardTop).coerceAtLeast(0) } ?: 0
    val revealBody = (top + caption + margin - keyboardTop).coerceAtLeast(0)
    val shift = minOf(overlap, revealBody, (top - area.top).coerceAtLeast(0))
    val viewport = offsetBy(0, -shift)
    val pan = minOf(overlap - shift, (viewport.bottom - keyboardTop).coerceAtLeast(0))
    return FloatingPlacement(viewport, minOf(viewport.bottom, keyboardTop), pan)
}

internal fun FloatingBounds.resizeInside(
    area: FloatingBounds,
    dx: Int,
    dy: Int,
    minWidth: Int,
    minHeight: Int,
): FloatingBounds {
    val x = (right + dx).coerceIn((left + minWidth).coerceAtMost(area.right), area.right)
    val y = (bottom + dy).coerceIn((top + minHeight).coerceAtMost(area.bottom), area.bottom)
    return copy(right = x, bottom = y)
}

internal fun FloatingBounds.cornerAt(x: Float, y: Float): FloatingCorner {
    val rightSide = x >= left + width / 2f
    val bottomSide = y >= top + height / 2f
    return FloatingCorner.entries.first { it.right == rightSide && it.bottom == bottomSide }
}

internal fun FloatingBounds.anchored(corner: FloatingCorner, width: Int, height: Int, margin: Int): FloatingBounds {
    val x = if (corner.right) right - margin - width else left + margin
    val y = if (corner.bottom) bottom - margin - height else top + margin
    return FloatingBounds(x, y, x + width, y + height).fitInside(this)
}

internal fun FloatingBounds.centered(width: Int, height: Int): FloatingBounds {
    val x = left + (this.width - width) / 2
    val y = top + (this.height - height) / 2
    return FloatingBounds(x, y, x + width, y + height).fitInside(this)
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
    SPLIT_START(DockSplitSide.START), SPLIT_END(DockSplitSide.END), MAXIMIZE, COMPACT,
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

    fun intention(origin: Offset, pointer: Offset, velocity: Offset): FloatingDropIntent? {
        val delta = pointer - origin
        val x = abs(delta.x)
        val y = abs(delta.y)
        if (x >= minimumTravel && x >= y * DIRECTION_RATIO && pointer.y in top.toFloat()..(top + height).toFloat()) {
            val left = delta.x < 0f
            val distance = if (left) pointer.x - area.left else area.right - pointer.x
            val approach = width * 2f
            val progress = ((approach + width - distance) / approach).coerceIn(0f, 1f)
            if (progress > 0f) return FloatingDropIntent(if (left) FloatingDrop.SPLIT_START else FloatingDrop.SPLIT_END, progress)
        }
        if (y < minimumTravel / 2f || y < x * DIRECTION_RATIO) return null
        val up = delta.y < 0f
        val available = if (up) origin.y - area.top else area.bottom - origin.y
        val threshold = minOf(verticalTravel, (available * 0.9f).coerceAtLeast(minimumTravel * 1.5f))
        val projected = if (velocity.y * delta.y > 0f && abs(velocity.y) >= abs(velocity.x) * DIRECTION_RATIO) {
            (abs(velocity.y) * FLOATING_PROJECTION_SECONDS).coerceAtMost(maxProjection)
        } else 0f
        val progress = ((y + projected) / threshold).coerceIn(0f, if (y >= minimumTravel) 1f else 0.85f)
        return FloatingDropIntent(if (up) FloatingDrop.MAXIMIZE else FloatingDrop.COMPACT, progress)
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

internal fun compactSize(sourceWidth: Int, sourceHeight: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
    val scale = minOf(maxWidth.toFloat() / sourceWidth.coerceAtLeast(1),
        maxHeight.toFloat() / sourceHeight.coerceAtLeast(1))
    return (sourceWidth * scale).roundToInt().coerceAtLeast(1) to
        (sourceHeight * scale).roundToInt().coerceAtLeast(1)
}

internal fun FloatingBounds.previewImageBounds(sourceWidth: Int, sourceHeight: Int): FloatingBounds {
    val (w, h) = compactSize(sourceWidth, sourceHeight, width, height)
    return centered(w, h)
}

internal fun snapshotMatchesTask(width: Int, height: Int, taskWidth: Int, taskContentHeight: Int): Boolean {
    if (width <= 0 || height <= 0 || taskWidth <= 0 || taskContentHeight <= 0) return false
    val ratio = (width.toDouble() * taskContentHeight) / (height.toDouble() * taskWidth)
    return ratio in 0.82..1.22
}
