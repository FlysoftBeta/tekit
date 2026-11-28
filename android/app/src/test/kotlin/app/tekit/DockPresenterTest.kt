package app.tekit

import app.tekit.protocol.RecentTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DockPresenterTest {
    private fun task(id: Int, packageName: String, at: Long, label: String? = null) = RecentTask(
        taskId = id,
        packageName = packageName,
        baseActivity = "$packageName/.Main",
        topActivity = null,
        label = label,
        color = 0,
        lastActiveAt = at,
        running = true,
    )

    private val labels = mapOf("com.a" to "Alpha", "com.b" to "Beta")

    @Test
    fun `every task becomes one card ordered by recency`() {
        val cards = DockPresenter.present(
            listOf(task(1, "com.a", at = 10), task(2, "com.b", at = 30), task(3, "com.a", at = 20)),
            ownPackage = "app.tekit",
            appLabel = { labels.getValue(it) },
        )
        assertEquals(listOf(listOf(2), listOf(3), listOf(1)), cards.map { it.taskIds })
        assertEquals(listOf("task-2", "task-3", "task-1"), cards.map { it.key })
    }

    @Test
    fun `tekit's own tasks are not shown`() {
        val cards = DockPresenter.present(
            listOf(task(1, "app.tekit", at = 10), task(2, "com.a", at = 5)),
            ownPackage = "app.tekit",
            appLabel = { labels.getValue(it) },
        )
        assertEquals(listOf("com.a"), cards.map { it.packageName })
    }

    @Test
    fun `a task label becomes the title and the app name the subtitle`() {
        val (labelled, plain) = DockPresenter.present(
            listOf(task(1, "com.a", at = 2, label = "Report.docx"), task(2, "com.b", at = 1)),
            ownPackage = "app.tekit",
            appLabel = { labels.getValue(it) },
        )
        assertEquals("Report.docx", labelled.title)
        assertEquals("Alpha", labelled.subtitle)
        assertEquals("Beta", plain.title)
        assertNull(plain.subtitle)
    }

    @Test
    fun `elapsed time is worded in steps`() {
        val minute = 60_000L
        val now = 1_000 * minute
        assertEquals(Elapsed.JustNow, Elapsed.between(now, now - 30_000))
        assertEquals(Elapsed.JustNow, Elapsed.between(now, now + minute))
        assertEquals(Elapsed.Minutes(5), Elapsed.between(now, now - 5 * minute))
        assertEquals(Elapsed.Hours(3), Elapsed.between(now, now - 200 * minute))
        assertEquals(Elapsed.Yesterday, Elapsed.between(now, now - 30 * 60 * minute))
        assertEquals(Elapsed.Days(3), Elapsed.between(now, now - 3 * 24 * 60 * minute))
    }
}
