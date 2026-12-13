package app.tekit.vpn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAdminWindowTest {
    private var now = 1_000_000_000L
    private val window = LocalAdminWindow(windowMillis = 60_000, nanoTime = { now })

    @Test
    fun startsInactive() {
        assertFalse(window.active)
        assertEquals(0, window.remainingMillis)
    }

    @Test
    fun staysActiveForTheWholeWindow() {
        window.activate()
        assertTrue(window.active)
        assertEquals(60_000, window.remainingMillis)

        now += 59_999L * NANOS_PER_MILLI
        assertTrue(window.active)

        now += NANOS_PER_MILLI
        assertFalse(window.active)
        assertEquals(0, window.remainingMillis)
    }

    @Test
    fun activateRestartsTheDeadline() {
        window.activate()
        now += 30_000L * NANOS_PER_MILLI
        assertEquals(30_000, window.remainingMillis)

        window.activate()
        assertEquals(60_000, window.remainingMillis)
        assertTrue(window.active)
    }

    @Test
    fun clearEndsAnOpenWindow() {
        window.activate()
        window.clear()

        assertFalse(window.active)
        assertEquals(0, window.remainingMillis)
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

class LocalAdminControllerTest {
    @After
    fun clearWindow() {
        LocalAdminController.onCheckServed()
    }

    @Test
    fun activatePublishesActiveUntilCheckServed() {
        assertFalse(LocalAdminController.active.value)

        LocalAdminController.activate()
        assertTrue(LocalAdminController.active.value)

        LocalAdminController.onCheckServed()
        assertFalse(LocalAdminController.active.value)
    }
}
