package app.tekit.daemon.eng

import app.tekit.protocol.SystemUpdateWindowState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SystemUpdateWindowTest {
    @Test
    fun `enabling the window expires it after five minutes`() = runTest {
        var now = 1_000L
        val window = SystemUpdateWindow(this) { now }
        assertEquals(SystemUpdateWindowState(active = false, expiresAt = null), window.current())

        assertEquals(SystemUpdateWindowState(active = true, expiresAt = 1_000L + DURATION_MS), window.set(true))
        advanceTimeBy(DURATION_MS)
        runCurrent()
        assertEquals(SystemUpdateWindowState(active = false, expiresAt = null), window.current())
    }

    @Test
    fun `disabling the window ends it before the deadline`() = runTest {
        var now = 10L
        val window = SystemUpdateWindow(this) { now }
        window.set(true)

        now += 1_000L
        assertEquals(SystemUpdateWindowState(active = false, expiresAt = null), window.set(false))
        advanceTimeBy(DURATION_MS * 2)
        runCurrent()
        assertEquals(SystemUpdateWindowState(active = false, expiresAt = null), window.current())
    }

    @Test
    fun `enabling again restarts the five minutes`() = runTest {
        var now = 0L
        val window = SystemUpdateWindow(this) { now }
        window.set(true)

        now = 60_000L
        assertEquals(now + DURATION_MS, window.set(true).expiresAt)
        advanceTimeBy(DURATION_MS)
        runCurrent()
        assertEquals(SystemUpdateWindowState(active = false, expiresAt = null), window.current())
    }

    private companion object {
        const val DURATION_MS = 5 * 60 * 1000L
    }
}
