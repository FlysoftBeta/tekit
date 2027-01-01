package app.tekit.dock

import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.FloatingBounds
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

internal fun splitTarget(x: Float, y: Float, area: FloatingBounds, includeCenter: Boolean): DockSplitSide? {
    if (x < area.left || x > area.right || y < area.top || y > area.bottom || area.width <= 0 || area.height <= 0) return null
    val along = if (area.width >= area.height) (x - area.left) / area.width else (y - area.top) / area.height
    return when {
        along <= 0.24f -> DockSplitSide.START
        along >= 0.76f -> DockSplitSide.END
        includeCenter -> if (along < 0.5f) DockSplitSide.START else DockSplitSide.END
        else -> null
    }
}
