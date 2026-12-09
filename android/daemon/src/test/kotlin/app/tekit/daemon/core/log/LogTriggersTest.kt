package app.tekit.daemon.core.log

import app.tekit.protocol.LogKeywordPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogTriggersTest {
    @Test
    fun `a keyword matches case-insensitively as a substring`() {
        val matcher = KeywordMatcher(listOf("fatal exception", "ANR in"))
        assertEquals("KEYWORD:fatal exception", matcher.match("E AndroidRuntime: FATAL EXCEPTION: main"))
        assertEquals("KEYWORD:ANR in", matcher.match("I am_anr: anr in com.example"))
        assertNull(matcher.match("I something harmless"))
    }

    @Test
    fun `blank keywords never match`() {
        val matcher = KeywordMatcher(listOf("", "  "))
        assertNull(matcher.match("anything"))
    }

    @Test
    fun `presets match the system log lines they name`() {
        val cases = mapOf(
            LogKeywordPreset.FORCE_STOP to listOf(
                "12-09 15:16:39.781   703  2048 I ActivityManager: Force stopping com.android.settings appid=1000 user=0: from pid 2527",
            ),
            LogKeywordPreset.CRASH to listOf(
                "12-09 15:16:44.229  2849  2849 E AndroidRuntime: FATAL EXCEPTION: main",
                "12-09 15:16:44.229  2849  2849 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)",
            ),
            LogKeywordPreset.APP_START to listOf(
                "12-09 15:16:41.574   703   740 I ActivityManager: Start proc 2849:com.android.settings/1000 for next-top-activity {com.android.settings/com.android.settings.Settings}",
                "12-09 15:16:41.349   703   740 I ActivityManager: Start proc 2831:com.android.devicediagnostics/u0a112 for broadcast {x/y}",
            ),
            LogKeywordPreset.PACKAGE_CHANGE to listOf(
                "12-09 15:16:48.864   703   764 I PackageManager: installation completed for package:app.tekit.test. Final code path: /data/app/x",
                "12-09 15:16:51.002   703   764 I PackageManager: Update package app.tekit.test code path from /data/app/a to /data/app/b; Retain data",
                "12-09 15:16:46.279   703   739 I ActivityManager: Force stopping app.tekit.test appid=10230 user=-1: deletePackageX",
                "12-09 15:16:46.606   703   764 I ActivityManager: Force stopping app.tekit.test appid=10230 user=0: pkg removed",
            ),
        )
        for ((preset, lines) in cases) {
            val matcher = KeywordMatcher(emptyList(), listOf(preset))
            for (line in lines) assertEquals(line, "PRESET:${preset.name}", matcher.match(line))
            for ((other, otherLines) in cases) {
                if (other == preset) continue
                for (line in otherLines) assertNull(line, matcher.match(line))
            }
        }
    }

    @Test
    fun `presets match nothing unless enabled`() {
        val line = "12-09 15:16:44.229  2849  2849 E AndroidRuntime: FATAL EXCEPTION: main"
        assertNull(KeywordMatcher(emptyList()).match(line))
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
