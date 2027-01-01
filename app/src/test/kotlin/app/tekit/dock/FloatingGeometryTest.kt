package app.tekit.dock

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
        assertNull(floatingDrop(90f, 500f, display, strip = 34))
        assertEquals(FloatingDrop.SPLIT_START, floatingDrop(12f, 500f, display, strip = 34))
        assertEquals(FloatingDrop.SPLIT_END, floatingDrop(1901f, 500f, display, strip = 34))
        assertEquals(FloatingDrop.MAXIMIZE, floatingDrop(900f, 50f, display, strip = 34))
        assertEquals(FloatingDrop.COMPACT, floatingDrop(900f, 1120f, display, strip = 34))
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
    fun captionStartsAtTheUsableTopWhenTheTaskBoundsAreAboveIt() {
        assertEquals(
            FloatingBounds(217, 41, 963, 113),
            FloatingBounds(217, -316, 963, 797).captionInside(display, height = 72),
        )
    }

    @Test
    fun compactCardPreservesTheTaskAspectRatio() {
        assertEquals(234 to 132, compactSize(1920, 1080, 234, 146))
        assertEquals(82 to 146, compactSize(1080, 1920, 234, 146))
    }

    @Test
    fun aLiveDragPreviewPreservesTheSnapshotPixelsBelowTheCaption() {
        val moved = FloatingBounds(200, 150, 1313, 896).offsetBy(93, -21)
        assertEquals(FloatingBounds(293, 201, 850, 538), moved.previewImageBounds(557, 337, captionHeight = 72))
    }

    @Test
    fun aSmallerLiveResizePreviewClipsWithoutShrinkingThePixels() {
        val resized = FloatingBounds(300, 200, 1100, 900)
        assertEquals(FloatingBounds(300, 272, 1100, 900), resized.previewImageBounds(1600, 900, captionHeight = 72))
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
        assertEquals(FloatingBounds(100, 127, 334, 259), card.previewImageBounds(1920, 1080, captionHeight = 0))
    }

    @Test
    fun stalePortraitSnapshotDoesNotFitALandscapeTask() {
        assertFalse(snapshotMatchesTask(746, 1113, 1113, 674))
        assertTrue(snapshotMatchesTask(557, 337, 1113, 674))
    }
}
