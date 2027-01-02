package app.tekit.dock

import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DockSnapshotTest {
    private val width = 96
    private val height = 72
    private val paper = 0xFFF4F4F4.toInt()
    private val black = 0xFF030303.toInt()

    private fun sample(fill: (Int, Int) -> Int) = IntArray(width * height) { i -> fill(i % width, i / width) }

    @Test
    fun trimsTheRightBlankPartOfAPortraitTaskSnapshot() {
        val pixels = sample { x, _ -> if (x < 42) paper else black }
        assertEquals(IntRect(0, 0, 42, 72), dockSnapshotContent(pixels, width, height))
    }

    @Test
    fun trimsPaddingOnTwoEdgesWithoutMovingTheVisibleContent() {
        val pixels = sample { x, y -> if (x < 76 && y < 50) paper else black }
        assertEquals(IntRect(0, 0, 76, 50), dockSnapshotContent(pixels, width, height))
    }

    @Test
    fun preservesCenteredLetterboxingAndThinBlackInsets() {
        val letterboxed = sample { x, _ -> if (x in 16..79) paper else black }
        val smallInset = sample { _, y -> if (y >= 3) paper else black }
        assertNull(dockSnapshotContent(letterboxed, width, height))
        assertNull(dockSnapshotContent(smallInset, width, height))
    }

    @Test
    fun preservesBlackScreensWithSparseContent() {
        val pixels = sample { x, y -> if (x < 63 && (y in 4..8 || y in 64..68)) paper else black }
        assertNull(dockSnapshotContent(pixels, width, height))
    }
}
