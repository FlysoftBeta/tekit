package app.tekit.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LogTriggersTest {
    @Test
    fun `a keyword matches case-insensitively as a substring and yields one match`() {
        val matcher = KeywordMatcher(listOf("fatal exception", "ANR in"))

        assertEquals(
            KeywordMatcher.Match(LogReason.KEYWORD, "fatal exception"),
            matcher.match("E AndroidRuntime: FATAL EXCEPTION: main"),
        )
        assertEquals(
            KeywordMatcher.Match(LogReason.KEYWORD, "ANR in"),
            matcher.match("I am_anr: anr in com.example"),
        )
        assertNull(matcher.match("I something harmless"))
    }

    @Test
    fun `blank keywords never match`() {
        val matcher = KeywordMatcher(listOf("", "  "))

        assertNull(matcher.match("anything"))
    }

    @Test
    fun `a line matching several keywords opens only the first match`() {
        val matcher = KeywordMatcher(listOf("first", "second"))

        assertEquals(
            KeywordMatcher.Match(LogReason.KEYWORD, "first"),
            matcher.match("first then second"),
        )
    }

    @Test
    fun `presets match the system log lines they name`() {
        val cases = mapOf(
            LogPreset.FORCE_STOP to listOf(
                "12-09 15:16:39.781   703  2048 I ActivityManager: Force stopping com.android.settings appid=1000 user=0: from pid 2527",
            ),
            LogPreset.CRASH to listOf(
                "12-09 15:16:44.229  2849  2849 E AndroidRuntime: FATAL EXCEPTION: main",
                "12-09 15:16:44.229  2849  2849 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR)",
            ),
            LogPreset.APP_START to listOf(
                "12-09 15:16:41.574   703   740 I ActivityManager: Start proc 2849:com.android.settings/1000 for next-top-activity {com.android.settings/com.android.settings.Settings}",
                "12-09 15:16:41.349   703   740 I ActivityManager: Start proc 2831:com.android.devicediagnostics/u0a112 for broadcast {x/y}",
            ),
            LogPreset.PACKAGE_CHANGE to listOf(
                "12-09 15:16:48.864   703   764 I PackageManager: installation completed for package:app.tekit.test. Final code path: /data/app/x",
                "12-09 15:16:51.002   703   764 I PackageManager: Update package app.tekit.test code path from /data/app/a to /data/app/b; Retain data",
                "12-09 15:16:46.279   703   739 I ActivityManager: Force stopping app.tekit.test appid=10230 user=-1: deletePackageX",
                "12-09 15:16:46.606   703   764 I ActivityManager: Force stopping app.tekit.test appid=10230 user=0: pkg removed",
            ),
        )

        for ((preset, lines) in cases) {
            val matcher = KeywordMatcher(emptyList(), listOf(preset.name))
            for (line in lines) {
                assertEquals(line, KeywordMatcher.Match(LogReason.PRESET, preset.name), matcher.match(line))
            }
            for ((other, otherLines) in cases) {
                if (other == preset) continue
                for (line in otherLines) assertNull(line, matcher.match(line))
            }
        }
    }

    @Test
    fun `presets match nothing unless enabled and an unknown name is ignored`() {
        val line = "12-09 15:16:44.229  2849  2849 E AndroidRuntime: FATAL EXCEPTION: main"

        assertNull(KeywordMatcher(emptyList()).match(line))
        assertNull(KeywordMatcher(emptyList(), listOf("NOT_A_PRESET")).match(line))
    }

    @Test
    fun `the lookback is bounded by line count`() {
        val ring = LogRing(maxLines = 3, maxBytes = 1_024)

        listOf("one", "two", "three", "four").forEach(ring::add)

        assertEquals(3, ring.size)
        assertEquals(listOf("two", "three", "four"), ring.snapshot())
    }

    @Test
    fun `the lookback is bounded by bytes`() {
        val ring = LogRing(maxLines = 10, maxBytes = 10)

        listOf("1234", "1234", "1234").forEach(ring::add)

        assertEquals(listOf("1234", "1234"), ring.snapshot())
    }

    @Test
    fun `one oversized line is still kept`() {
        val ring = LogRing(maxLines = 10, maxBytes = 3)

        ring.add("abcdef")

        assertEquals(listOf("abcdef"), ring.snapshot())
    }

    @Test
    fun `clear empties the lookback`() {
        val ring = LogRing()
        ring.add("line")

        ring.clear()

        assertEquals(0, ring.size)
        assertEquals(emptyList<String>(), ring.snapshot())
    }
}
