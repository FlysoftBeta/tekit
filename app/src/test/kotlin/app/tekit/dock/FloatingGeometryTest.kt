package app.tekit.dock

import androidx.compose.ui.geometry.Offset
import app.tekit.protocol.FloatingBounds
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
    fun compactCardsCanAnchorAtEveryCorner() {
        assertEquals(FloatingBounds(12, 53, 212, 153), display.anchored(FloatingCorner.TOP_LEFT, 200, 100, 12))
        assertEquals(FloatingBounds(1708, 53, 1908, 153), display.anchored(FloatingCorner.TOP_RIGHT, 200, 100, 12))
        assertEquals(FloatingBounds(12, 1027, 212, 1127), display.anchored(FloatingCorner.BOTTOM_LEFT, 200, 100, 12))
        assertEquals(FloatingBounds(1708, 1027, 1908, 1127), display.anchored(FloatingCorner.BOTTOM_RIGHT, 200, 100, 12))
    }

    @Test
    fun dockIconsSplitAtTheSidesAndOpenCompactInTheCenter() {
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
        assertEquals(FloatingDropIntent(FloatingDrop.COMPACT, 1f), zones.intention(start, Offset(900f, 800f), Offset.Zero))
        assertFalse(zones.intention(start, Offset(900f, 470f), Offset.Zero)!!.armed)
        assertTrue(zones.intention(start, Offset(900f, 470f), Offset(0f, -1_200f))!!.armed)
        assertFalse(zones.intention(start, Offset(900f, 470f), Offset(0f, 1_200f))!!.armed)
        assertFalse(zones.intention(start, Offset(900f, 513f), Offset(0f, -1_200f))!!.armed)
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
    fun compactCardPreservesTheTaskAspectRatio() {
        assertEquals(234 to 132, compactSize(1920, 1080, 234, 146))
        assertEquals(82 to 146, compactSize(1080, 1920, 234, 146))
    }

    @Test
    fun aPortraitDisplayReorientsItsLandscapeHostInsideTheWorkArea() {
        val window = FloatingBounds(403, 217, 1516, 963)
        assertEquals(FloatingBounds(403, 41, 1024, 1139),
            window.fitDisplayOrientation(display, displayWidth = 674, displayHeight = 1113, captionHeight = 72))
    }

    @Test
    fun aCardPreviewCentersItsImageWithoutStretching() {
        val card = FloatingBounds(100, 120, 334, 266)
        assertEquals(FloatingBounds(100, 127, 334, 259), card.previewImageBounds(1920, 1080))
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

    @Test
    fun stalePortraitSnapshotDoesNotFitALandscapeTask() {
        assertFalse(snapshotMatchesTask(746, 1113, 1113, 674))
        assertTrue(snapshotMatchesTask(557, 337, 1113, 674))
    }
}
