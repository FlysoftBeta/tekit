package app.tekit.dock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DockTaskBoardTest {
    @Test
    fun disconnectHidesTaskBoardAndOldRepliesCannotRestoreIt() {
        val grid = AppGrid(emptyList(), emptyList())
        val board = DockBoard(previous = null, others = emptyList())
        val ready = DockUiState(apps = grid, canPin = true)
            .forDaemon(1, "offline")
            .withTaskBoard(1, board)
        assertEquals(DockTasks.Ready(board), ready.tasks)

        val offline = ready.forDaemon(null, "offline")
        assertEquals(DockTasks.Unavailable("offline"), offline.tasks)
        assertSame(grid, offline.apps)
        assertEquals(ready.canPin, offline.canPin)
        assertSame(offline, offline.withTaskBoard(1, board))

        val reconnecting = offline.forDaemon(2, "offline")
        assertEquals(DockTasks.Loading, reconnecting.tasks)
        assertSame(reconnecting, reconnecting.withTaskBoard(1, board))
        assertEquals(DockTasks.Ready(board), reconnecting.withTaskBoard(2, board).tasks)
    }
}
