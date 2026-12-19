package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class BootstrapScriptsTest {
    @Test
    fun acceptsTheMainUserAndProfileUserIds() {
        assertEquals(0, requireValidUserId(0))
        assertEquals(Endpoints.MAX_USER_ID, requireValidUserId(Endpoints.MAX_USER_ID))
        assertThrows(IllegalArgumentException::class.java) { requireValidUserId(-1) }
        assertThrows(IllegalArgumentException::class.java) {
            requireValidUserId(Endpoints.MAX_USER_ID + 1)
        }
    }

    @Test
    fun parsesThePidsPrintedByPidof() {
        assertEquals(listOf(123, 456), parsePids("123 456\n"))
        assertEquals(emptyList<Int>(), parsePids(" \n"))
        assertFalse(parsePids("not-a-pid").isNotEmpty())
    }
}
