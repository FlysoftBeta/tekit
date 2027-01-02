package app.tekit.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import app.tekit.dock.DockDrop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DockSplitDragTest {
    @Test
    fun `small Dock cancels around the source tile`() {
        val dock = Rect(120f, 750f, 1480f, 880f)
        val tile = Rect(650f, 760f, 750f, 850f)
        val drag = DockSplitDrag().apply { size = IntSize(1600, 900) }
        val cancel = dockDropCancelArea(dock, tile, padding = 16f)
        val item = DockSplitDrag.Item(Offset(650f, 840f), null, true, cancel)

        assertEquals(Rect(634f, 750f, 766f, 866f), cancel)
        assertNull(drag.target(item))
        assertEquals(DockDrop.FLOAT, drag.target(item.copy(position = Offset(450f, 840f))))
    }

    @Test
    fun `a Dock covering the lower split target uses a cutout around the dragged tile`() {
        val dock = Rect(0f, 1150f, 900f, 1600f)
        val tile = Rect(50f, 1260f, 150f, 1360f)
        val drag = DockSplitDrag().apply { size = IntSize(900, 1600) }
        val cancel = dockDropCancelArea(dock, tile, padding = 16f)
        val item = DockSplitDrag.Item(Offset(150f, 1320f), null, true, cancel)

        assertEquals(Rect(34f, 1244f, 166f, 1376f), cancel)
        assertNull(drag.target(item))
        assertEquals(DockDrop.SPLIT_END, drag.target(item.copy(position = Offset(500f, 1450f))))
    }
}
