package app.tekit.dock

import app.tekit.protocol.RecentTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
        assertSame(offline, offline.withTaskFailure(1, "late failure"))

        val reconnecting = offline.forDaemon(2, "offline")
        assertEquals(DockTasks.Loading, reconnecting.tasks)
        assertSame(reconnecting, reconnecting.withTaskBoard(1, board))
        val reconnected = reconnecting.withTaskBoard(2, board)
        assertEquals(DockTasks.Ready(board), reconnected.tasks)
        assertSame(reconnected, reconnected.withTaskFailure(1, "late failure"))
        assertEquals(DockTasks.Unavailable("current failure"), reconnected.withTaskFailure(2, "current failure").tasks)
    }

    @Test
    fun aReattachedDaemonCanReturnTheSameTaskIdWithoutReusingTheOldCard() {
        val input = DockInput(
            tasks = listOf(RecentTask(43, "example.app", null, null, null, 100L, true)),
            generation = 1L,
            history = DockHistory(),
            now = 100L,
            hiddenActivities = emptySet(),
            appLabel = { "App" },
            installed = { true },
        )
        val oldCard = DockPresenter.present(input).cards.single()
        val newCard = DockPresenter.present(input.copy(generation = 2L)).cards.single()
        assertEquals(oldCard.key, newCard.key)
        assertNotEquals(oldCard, newCard)
        assertEquals(DockCardState.Task(1L, listOf(43), running = true), oldCard.state)
        assertEquals(DockCardState.Task(2L, listOf(43), running = true), newCard.state)
    }
}
