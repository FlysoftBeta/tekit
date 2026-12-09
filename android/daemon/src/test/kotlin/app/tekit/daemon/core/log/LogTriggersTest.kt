package app.tekit.daemon.core.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogTriggersTest {
    @Test
    fun `a keyword matches case-insensitively as a substring`() {
        val matcher = KeywordMatcher(listOf("fatal exception", "ANR in"))
        assertEquals("fatal exception", matcher.match("E AndroidRuntime: FATAL EXCEPTION: main"))
        assertEquals("ANR in", matcher.match("I am_anr: anr in com.example"))
        assertNull(matcher.match("I something harmless"))
    }

    @Test
    fun `blank keywords never match`() {
        val matcher = KeywordMatcher(listOf("", "  "))
        assertNull(matcher.match("anything"))
    }

    @Test
    fun `a trigger inside the window extends the deadline and adds its reason`() {
        val window = ItemWindow("BOOT", now = 1_000, windowMs = 30_000)
        assertEquals(31_000, window.deadline)
        window.extend("KEYWORD:crash", now = 10_000, windowMs = 30_000)
        assertEquals(40_000, window.deadline)
        assertEquals(listOf("BOOT", "KEYWORD:crash"), window.reasons)
        window.extend("KEYWORD:crash", now = 12_000, windowMs = 30_000)
        assertEquals(listOf("BOOT", "KEYWORD:crash"), window.reasons)
        assertFalse(window.isDue(41_999))
        assertTrue(window.isDue(42_000))
    }

    @Test
    fun `an extension never shortens the deadline`() {
        val window = ItemWindow("MANUAL", now = 0, windowMs = 60_000)
        window.extend("KEYWORD:x", now = 1_000, windowMs = 5_000)
        assertEquals(60_000, window.deadline)
    }

    @Test
    fun `live lines the dump already holds are dropped`() {
        val last = "12-09 10:00:02.000  100  100 I Tag: dumped last"
        val overlap = DumpOverlap(last)
        assertFalse(overlap.isNew("12-09 10:00:01.500  100  100 I Tag: older"))
        assertFalse(overlap.isNew(last))
        assertTrue(overlap.isNew("12-09 10:00:02.001  100  100 I Tag: next"))
        assertTrue(overlap.isNew("12-09 10:00:01.000  100  100 I Tag: after the end of the overlap"))
    }

    @Test
    fun `the overlap ends at the first later line when the dumped line never arrives`() {
        val overlap = DumpOverlap("12-09 10:00:02.000  100  100 I Tag: gone")
        assertFalse(overlap.isNew("--------- beginning of main"))
        assertTrue(overlap.isNew("12-09 10:00:03.000  100  100 I Tag: new"))
    }

    @Test
    fun `without a dumped line everything is new`() {
        assertTrue(DumpOverlap(null).isNew("anything"))
    }
}
