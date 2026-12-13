package app.tekit.rewriter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAdminTest {
    @Test
    fun theWindowExpiresClosesAndCanBeRestarted() {
        var now = 0L
        val admin = LocalAdmin(windowMillis = 1000, nanoTime = { now })
        assertFalse(admin.active)

        admin.activate()
        assertTrue(admin.active)
        assertEquals(1000L, admin.remainingMillis)

        now = 999_000_000L
        assertTrue(admin.active)
        now = 1_000_000_000L
        assertFalse(admin.active)
        assertEquals(0L, admin.remainingMillis)

        admin.activate()
        assertTrue(admin.active)
        admin.close()
        assertFalse(admin.active)
        admin.close()
    }
}

