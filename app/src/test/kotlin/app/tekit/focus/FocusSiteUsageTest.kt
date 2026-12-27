package app.tekit.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusSiteUsageTest {
    private fun minute(n: Int) = n * MINUTE_MS

    @Test
    fun siteRowsPartitionChromiumTimeAcrossForegroundGapsAndRetries() {
        val usage = listOf(
            AppUse(CHROMIUM_PACKAGE, minute(0), minute(3)),
            AppUse("com.android.settings", minute(3), minute(5)),
            AppUse(CHROMIUM_PACKAGE, minute(5), minute(12)),
        )
        val first = SiteVisit("regular.test", minute(0), minute(3))
        val recent = listOf(
            first,
            first,
            SiteVisit("regular.test", minute(2), minute(7)),
            SiteVisit("quick.test", minute(7), minute(9)),
            SiteVisit("outside.test", minute(3), minute(5)),
        )

        val result = attributeBrowser(usage, recent, minute(0), minute(12))

        assertEquals(mapOf("regular.test" to minute(5)), result.sites)
        assertEquals(minute(5), result.remainder)
    }

    @Test
    fun reportWindowCanPutAnOtherwiseFrequentSiteBackInChromium() {
        val usage = listOf(AppUse(CHROMIUM_PACKAGE, minute(0), minute(10)))
        val sites = listOf(SiteVisit("regular.test", minute(0), minute(8)))
        assertEquals(BrowserAttribution(emptyMap(), minute(6)), attributeBrowser(usage, sites, minute(4), minute(10)))
        assertEquals(BrowserAttribution(emptyMap(), minute(10)), attributeBrowser(usage, emptyList(), 0, minute(10)))
    }

    @Test
    fun wireValidationAcceptsOnlyRecentBoundedIntervalsAndCanonicalHostnames() {
        val now = minute(50)
        assertTrue(validSiteInterval("docs.example.test", minute(49), now, now))
        assertTrue(validSiteInterval("10.0.2.2", minute(49), now, now))
        assertFalse(validSiteInterval("https://docs.example.test?q=private", minute(49), now, now))
        assertFalse(validSiteInterval("Example.test", minute(49), now, now))
        assertFalse(validSiteInterval("docs.example.test", minute(46), now, now))
        assertFalse(validSiteInterval("docs.example.test", minute(49), minute(51), now))
    }
}
