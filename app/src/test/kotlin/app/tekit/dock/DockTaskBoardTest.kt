package app.tekit.dock

import androidx.compose.ui.graphics.ImageBitmap
import app.tekit.protocol.RecentTask
import app.tekit.ui.LauncherApp
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DockTaskBoardTest {
    @Test
    fun disconnectHidesTaskBoardAndOldRepliesCannotRestoreIt() {
        val grid = AppGrid(listOf(LauncherApp("app.tekit", "Tekit", null, own = true)), emptyList())
        val local = DockUiState(apps = grid, canPin = true)
        assertEquals(DockTasks.Offline, local.tasks)

        val board = DockPresenter.present(taskInput)
        val card = board.cards.single()
        // A state transition only stores the image. It does not use Android bitmap operations.
        val image = Proxy.newProxyInstance(
            ImageBitmap::class.java.classLoader,
            arrayOf(ImageBitmap::class.java),
        ) { _, method, _ -> error("Unexpected bitmap call: ${method.name}") } as ImageBitmap
        val thumbnail = DockThumbnail(image, TileTint(seed = 0, dark = null), time = 1L)
        val ready = local
            .forDaemon(1)
            .withTaskBoard(1, board)
            .withThumbnail(card, thumbnail)
        assertEquals(DockTasks.Ready(board), ready.tasks)
        assertSame(thumbnail, ready.thumbnails[card.key])

        val offline = ready.forDaemon(null)
        assertEquals(DockTasks.Offline, offline.tasks)
        assertSame(grid, offline.apps)
        assertEquals(ready.canPin, offline.canPin)
        assertTrue(offline.thumbnails.isEmpty())
        assertSame(offline, offline.withTaskBoard(1, board))
        assertSame(offline, offline.withTaskFailure(1, "late failure"))
        assertSame(offline, offline.withThumbnail(card, thumbnail))

        val reconnecting = offline.forDaemon(2)
        assertEquals(DockTasks.Loading, reconnecting.tasks)
        assertSame(reconnecting, reconnecting.withTaskBoard(1, board))
        val newBoard = DockPresenter.present(taskInput.copy(generation = 2L))
        val reconnected = reconnecting.withTaskBoard(2, newBoard)
        assertEquals(DockTasks.Ready(newBoard), reconnected.tasks)
        assertTrue(reconnected.thumbnails.isEmpty())
        assertSame(reconnected, reconnected.withThumbnail(card, thumbnail))
        assertSame(reconnected, reconnected.withTaskFailure(1, "late failure"))
        assertEquals(DockTasks.Failed("current failure"), reconnected.withTaskFailure(2, "current failure").tasks)
    }

    @Test
    fun aReattachedDaemonCanReturnTheSameTaskIdWithoutReusingTheOldCard() {
        val oldCard = DockPresenter.present(taskInput).cards.single()
        val newCard = DockPresenter.present(taskInput.copy(generation = 2L)).cards.single()
        assertEquals(oldCard.key, newCard.key)
        assertNotEquals(oldCard, newCard)
        assertEquals(DockCardState.Task(1L, listOf(43), running = true), oldCard.state)
        assertEquals(DockCardState.Task(2L, listOf(43), running = true), newCard.state)
    }

    private val taskInput = DockInput(
        tasks = listOf(RecentTask(43, "example.app", null, null, null, 100L, true)),
        generation = 1L,
        history = DockHistory(),
        now = 100L,
        hiddenActivities = emptySet(),
        appLabel = { "App" },
        installed = { true },
    )
}
