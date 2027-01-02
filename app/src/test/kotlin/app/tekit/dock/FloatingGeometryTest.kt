package app.tekit.dock

import androidx.compose.ui.geometry.Offset
import app.tekit.protocol.FloatingBounds
import app.tekit.protocol.FloatingLaunchLayout
import app.tekit.protocol.FloatingOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun proportionalResizeKeepsTheContentRatioAtTheDisplayEdgeAndMinimumSize() {
        val window = FloatingBounds(300, 150, 1100, 622)
        val resized = window.resizeInside(display, 2000, 0, 250, 224, caption = 72, fixedAspect = true)
        assertEquals(FloatingBounds(300, 150, 1920, 1032), resized)
        val smaller = window.resizeInside(display, -2000, -2000, 250, 224, caption = 72, fixedAspect = true)
        assertEquals(FloatingBounds(300, 150, 604, 374), smaller)
    }

    @Test
    fun fiveResizeRegionsCrossTheContentEdgeAndLeaveTheCaptionClear() {
        val viewport = FloatingBounds(300, 150, 1100, 650)
        val placement = FloatingPlacement(viewport, viewport.bottom, 0)
        val regions = placement.resizeRegions(display, caption = 72, inset = 14, cornerInset = 27)
        assertEquals(mapOf(
            FloatingResizeEdge.LEFT to FloatingBounds(272, 222, 314, 623),
            FloatingResizeEdge.RIGHT to FloatingBounds(1086, 222, 1128, 623),
            FloatingResizeEdge.BOTTOM_LEFT to FloatingBounds(246, 623, 327, 704),
            FloatingResizeEdge.BOTTOM to FloatingBounds(327, 636, 1073, 678),
            FloatingResizeEdge.BOTTOM_RIGHT to FloatingBounds(1073, 623, 1154, 704),
        ), regions)
        val clipped = placement.copy(visibleBottom = 640, keyboardTop = 640).resizeRegions(display, 72, 14, 27)
        assertEquals(FloatingBounds(272, 222, 314, 640), clipped[FloatingResizeEdge.LEFT])
        assertNull(clipped[FloatingResizeEdge.BOTTOM])
        val keyboardBelow = placement.copy(keyboardTop = 658).resizeRegions(display, 72, 14, 27)
        assertEquals(658, keyboardBelow.getValue(FloatingResizeEdge.BOTTOM).bottom)
        assertEquals(658, keyboardBelow.getValue(FloatingResizeEdge.BOTTOM_RIGHT).bottom)
    }

    @Test
    fun sideCornerAndBottomDragsKeepTheirOppositeEdgesAnchored() {
        val window = FloatingBounds(300, 150, 1100, 622)
        assertEquals(FloatingBounds(230, 150, 1100, 622),
            window.resizeInside(display, -70, 80, 250, 224, edge = FloatingResizeEdge.LEFT))
        assertEquals(FloatingBounds(300, 150, 1100, 702),
            window.resizeInside(display, 90, 80, 250, 224, edge = FloatingResizeEdge.BOTTOM))
        assertEquals(FloatingBounds(230, 150, 1100, 702),
            window.resizeInside(display, -70, 80, 250, 224, edge = FloatingResizeEdge.BOTTOM_LEFT))
        assertEquals(FloatingBounds(200, 150, 1200, 722),
            window.resizeInside(display, 90, 100, 250, 224, edge = FloatingResizeEdge.BOTTOM, caption = 72, fixedAspect = true))
        assertEquals(FloatingBounds(100, 150, 1100, 722),
            window.resizeInside(display, -200, 80, 250, 224, edge = FloatingResizeEdge.LEFT, caption = 72, fixedAspect = true))
    }

    @Test
    fun edgeShelvesKeepTheirVerticalPositionAndFitWithinTheWorkArea() {
        assertEquals(FloatingBounds(0, 456, 96, 552), display.edgeShelf(FloatingEdge.LEFT, 504f, 96, 1))
        assertEquals(FloatingBounds(1824, 408, 1920, 600), display.edgeShelf(FloatingEdge.RIGHT, 504f, 96, 2))
        assertEquals(FloatingBounds(1824, 947, 1920, 1139), display.edgeShelf(FloatingEdge.RIGHT, 1139f, 96, 2))
        assertEquals(FloatingBounds(0, 41, 96, 1139), display.edgeShelf(FloatingEdge.LEFT, 504f, 96, 20))
    }

    @Test
    fun dockIconsSplitAtTheSidesAndOpenAFloatInTheCenter() {
        assertEquals(DockDrop.SPLIT_START, dockDrop(300f, 500f, display, canFloat = true))
        assertEquals(DockDrop.SPLIT_END, dockDrop(1700f, 500f, display, canFloat = true))
        assertEquals(DockDrop.FLOAT, dockDrop(900f, 500f, display, canFloat = true))
        assertNull(dockDrop(900f, 500f, display, canFloat = false))
    }

    @Test
    fun windowDropsUseSmallEdgeStripsAndKeepOrdinaryMovement() {
        val zones = FloatingDropZones(display, 34, 370, 54f, 208f, 145f)
        val start = Offset(900f, 550f)
        assertNull(zones.intention(start, Offset(240f, 510f), Offset.Zero))
        assertNull(zones.intention(Offset(900f, 240f), Offset(12f, 200f), Offset.Zero))
        assertEquals(FloatingDropIntent(FloatingDrop.SPLIT_START, 1f), zones.intention(start, Offset(12f, 500f), Offset.Zero))
        assertEquals(FloatingDropIntent(FloatingDrop.SPLIT_END, 1f), zones.intention(start, Offset(1901f, 500f), Offset.Zero))
        assertEquals(FloatingDropIntent(FloatingDrop.MAXIMIZE, 1f), zones.intention(start, Offset(900f, 300f), Offset.Zero))
        assertNull(zones.intention(start, Offset(900f, 800f), Offset.Zero))
        assertFalse(zones.intention(start, Offset(900f, 470f), Offset.Zero)!!.armed)
        assertTrue(zones.intention(start, Offset(900f, 470f), Offset(0f, -1_200f))!!.armed)
        assertFalse(zones.intention(start, Offset(900f, 470f), Offset(0f, 1_200f))!!.armed)
        assertFalse(zones.intention(start, Offset(900f, 513f), Offset(0f, -1_200f))!!.armed)
    }

    @Test
    fun aLargeWindowCanUseItsEdgeToSplitWhileItsCaptionStaysAwayFromTheTarget() {
        val zones = FloatingDropZones(display, 34, 370, 54f, 208f, 145f)
        val start = Offset(800f, 200f)
        val left = FloatingBounds(0, 180, 1260, 1000)
        val right = FloatingBounds(660, 180, 1920, 1000)
        assertEquals(FloatingDropIntent(FloatingDrop.SPLIT_START, 1f), zones.intention(start, Offset(550f, 215f), Offset.Zero, left))
        assertEquals(FloatingDropIntent(FloatingDrop.SPLIT_END, 1f), zones.intention(start, Offset(1000f, 215f), Offset.Zero, right))
        assertNull(zones.intention(start, Offset(785f, 215f), Offset.Zero, left))
        assertNull(zones.intention(start, Offset(550f, 215f), Offset.Zero, left.copy(bottom = 340)))
    }

    @Test
    fun backgroundCaptionLeavesTheForegroundWindowUntouched() {
        val caption = FloatingBounds(100, 100, 500, 170)
        val above = FloatingBounds(250, 90, 400, 450)
        assertEquals(listOf(FloatingBounds(100, 100, 250, 170), FloatingBounds(400, 100, 500, 170)),
            caption.visiblePieces(listOf(above)))
        assertEquals(emptyList<FloatingBounds>(), caption.visiblePieces(listOf(display)))
    }

    @Test
    fun aPortraitDisplayReorientsItsLandscapeHostInsideTheWorkArea() {
        val window = FloatingBounds(403, 217, 1516, 963)
        assertEquals(FloatingBounds(403, 41, 1024, 1139),
            window.fitDisplayOrientation(display, displayWidth = 674, displayHeight = 1113, captionHeight = 72))
    }

    @Test
    fun aLandscapeTaskReorientsItsPortraitHostWithoutCuttingOffContent() {
        val window = FloatingBounds(782, 41, 1385, 1139)
        assertEquals(FloatingBounds(782, 41, 1808, 716),
            window.fitDisplayOrientation(display, displayWidth = 1026, displayHeight = 603, captionHeight = 72))
    }

    @Test
    fun initialFloatUsesTheTaskRatioWithinTheWorkArea() {
        val bounds = display.initialFloat(FloatingLaunchLayout(1920, 1080), caption = 72)
        assertEquals(1239, bounds.width)
        assertEquals(697, bounds.height - 72)
        assertTrue(display.contains(bounds))
    }

    @Test
    fun initialFloatUsesTheDeclaredAxisWhenTheTaskRatioDisagrees() {
        val bounds = display.initialFloat(FloatingLaunchLayout(1920, 1080, FloatingOrientation.PORTRAIT), caption = 72)
        assertEquals(392, bounds.width)
        assertEquals(697, bounds.height - 72)
        val fallback = display.initialFloat(FloatingLaunchLayout(), caption = 72)
        assertEquals(929, fallback.width)
        assertEquals(697, fallback.height - 72)
    }

    @Test
    fun keyboardClipsTheOverlayAtOneToOneScaleAndPansAnOccludedEditor() {
        val bounds = FloatingBounds(400, 190, 1_200, 1_040)
        val passive = bounds.placeWithKeyboard(display, 640, null, 72, 20)
        assertEquals(bounds, passive.viewport)
        assertEquals(bounds.copy(bottom = 640), passive.window)
        assertEquals(0, passive.bodyPan)

        val editing = bounds.placeWithKeyboard(display, 640, 540, 72, 20)
        assertEquals(passive.window, editing.window)
        assertEquals(182, editing.bodyPan)
        assertEquals(bounds, bounds.placeWithKeyboard(display, null, 540, 72, 20).window)
    }

}
