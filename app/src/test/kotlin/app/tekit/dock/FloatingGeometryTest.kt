package app.tekit.dock

import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.FloatingBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FloatingGeometryTest {
    private val display = FloatingBounds(0, 41, 1920, 1139)

    @Test
    fun movingAndResizingKeepTheWholeRectInsideTheDisplay() {
        val window = FloatingBounds(300, 150, 1200, 1050)
        val moved = window.offsetBy(-800, 1000).fitInside(display)
        assertEquals(FloatingBounds(0, 239, 900, 1139), moved)
        assertEquals(
            FloatingBounds(300, 150, 1920, 374),
            window.resizeInside(display, 1600, -1900, minWidth = 250, minHeight = 224),
        )
    }

    @Test
    fun compactCardsCanAnchorAtEveryCorner() {
        assertEquals(FloatingBounds(12, 53, 212, 153), display.anchored(FloatingCorner.TOP_LEFT, 200, 100, 12))
        assertEquals(FloatingBounds(1708, 53, 1908, 153), display.anchored(FloatingCorner.TOP_RIGHT, 200, 100, 12))
        assertEquals(FloatingBounds(12, 1027, 212, 1127), display.anchored(FloatingCorner.BOTTOM_LEFT, 200, 100, 12))
        assertEquals(FloatingBounds(1708, 1027, 1908, 1127), display.anchored(FloatingCorner.BOTTOM_RIGHT, 200, 100, 12))
    }

    @Test
    fun dockCenterDropsSplitAndFloatingCenterDragsStayFloating() {
        assertEquals(DockSplitSide.START, splitTarget(900f, 500f, display, includeCenter = true))
        assertEquals(DockSplitSide.END, splitTarget(1100f, 500f, display, includeCenter = true))
        assertNull(splitTarget(900f, 500f, display, includeCenter = false))
        assertEquals(DockSplitSide.END, splitTarget(1900f, 500f, display, includeCenter = false))
    }
}
