package app.tekit.dock

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.R
import app.tekit.ui.LauncherApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DockDisconnectInstrumentedTest {
    @Test
    fun openDockSwitchesFromRecentTasksToLocalAppsWhenDaemonDisconnects() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val console = LauncherApp(app.packageName, app.getString(R.string.dock_console), icon = null, own = true)
        val generation = 1L
        val card = DockCard(
            key = "task-43",
            packageName = "example.app",
            component = null,
            title = "Sample task",
            subtitle = null,
            lastActiveAt = System.currentTimeMillis(),
            score = 0.0,
            state = DockCardState.Task(generation, listOf(43), running = true),
        )
        val board = DockBoard(previous = card, others = emptyList())
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val thumbnail = DockThumbnail(bitmap.asImageBitmap(), TileTint(seed = Color.BLUE, dark = true), time = 1L)
        val ready = DockUiState(apps = AppGrid(pinned = emptyList(), others = listOf(console)))
            .forDaemon(generation)
            .withTaskBoard(generation, board)
            .withThumbnail(card, thumbnail)

        val task = By.pkg(app.packageName).textContains(card.title)
        val closeAll = By.pkg(app.packageName).text(app.getString(R.string.dock_close_all))
        val consoleEntry = By.pkg(app.packageName).text(console.label)
        fun assertLocalGridVisible() {
            assertTrue(
                "Dock must show the local console entry",
                device.wait(Until.hasObject(consoleEntry), UI_TIMEOUT_MS) == true,
            )
            assertFalse("The recent task must disappear", device.hasObject(task))
            assertFalse("The close-all control must disappear", device.hasObject(closeAll))
        }

        val host = instrumentation.startActivitySync(
            Intent(app, DockFixtureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as DockFixtureActivity
        try {
            instrumentation.runOnMainSync { host.show(ready) }
            assertTrue("Dock must show the recent task", device.wait(Until.hasObject(task), UI_TIMEOUT_MS) == true)
            assertTrue(
                "Dock must enable close all",
                device.wait(Until.findObject(closeAll), UI_TIMEOUT_MS)?.isEnabled == true,
            )
            assertFalse("The app grid must start collapsed", device.hasObject(consoleEntry))
            assertSame(thumbnail, ready.thumbnails[card.key])

            val offline = ready.forDaemon(null)
            instrumentation.runOnMainSync { host.show(offline) }
            assertLocalGridVisible()
            assertTrue("Disconnect must discard the thumbnail", offline.thumbnails.isEmpty())

            val afterLateReplies = offline
                .withTaskBoard(generation, board)
                .withThumbnail(card, thumbnail.copy(time = 2L))
            instrumentation.runOnMainSync { host.show(afterLateReplies) }
            device.waitForIdle()
            assertLocalGridVisible()
            assertEquals(DockTasks.Offline, afterLateReplies.tasks)
            assertTrue("The late thumbnail must be discarded", afterLateReplies.thumbnails.isEmpty())
        } finally {
            instrumentation.runOnMainSync { host.finish() }
        }
    }

    private companion object {
        const val UI_TIMEOUT_MS = 8_000L
    }
}
