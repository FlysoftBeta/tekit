package app.tekit.focus

import org.junit.Assert.assertEquals
import org.junit.Test

class FocusUsageChartTest {
    @Test
    fun `stack segments follow the focus session across chart boundaries`() {
        val buckets = focusUsageBuckets(
            boundaries = listOf(0L, 60L, 120L, 180L),
            until = 118,
            usage = listOf(AppUse("first", 20, 70), AppUse("second", 75, 135)),
            sessions = listOf(FocusSession(FocusIntent.Study, 45, 95, 10), FocusSession(FocusIntent.Quick, 100, 125, 8)),
        )

        assertEquals(
            listOf(
                FocusUsageBucket(25, mapOf(FocusIntent.Study to 15L)),
                FocusUsageBucket(5, mapOf(FocusIntent.Study to 30L, FocusIntent.Quick to 18L)),
                FocusUsageBucket(0, emptyMap()),
            ),
            buckets,
        )
        assertEquals(93L, buckets.sumOf { it.total })
    }

    @Test
    fun `focus time with no foreground use leaves an empty bar`() {
        val buckets = focusUsageBuckets(
            boundaries = listOf(0L, 60L, 120L),
            until = 120,
            usage = listOf(AppUse("app", 0, 20)),
            sessions = listOf(FocusSession(FocusIntent.Study, 21, 115, 10)),
        )
        assertEquals(listOf(FocusUsageBucket(20, emptyMap()), FocusUsageBucket(0, emptyMap())), buckets)
    }
}
