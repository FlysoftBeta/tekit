package app.tekit.daemon

import app.tekit.protocol.ForegroundSwitch
import app.tekit.protocol.ForegroundSwitches
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemTasksTest {
    @Test
    fun mapsEveryFieldAndOffsetsTheWallClock() {
        val task = mapRecentTask(
            fields(
                taskId = 17,
                packageName = "com.example.one",
                baseActivity = "com.example.one/.Main",
                topActivity = "com.example.one/.Top",
                label = "One",
                lastActiveTime = 5_000L,
                running = true,
            ),
            wallOffset = 1_000_000L,
        )

        assertEquals(17, task?.taskId)
        assertEquals("com.example.one", task?.packageName)
        assertEquals("com.example.one/.Main", task?.baseActivity)
        assertEquals("com.example.one/.Top", task?.topActivity)
        assertEquals("One", task?.label)
        assertEquals(1_005_000L, task?.lastActiveAt)
        assertEquals(true, task?.running)
    }

    @Test
    fun dropsOtherUsersAndTasksWithoutAPackage() {
        assertNull(mapRecentTask(fields(userId = 10), wallOffset = 0))
        assertNull(mapRecentTask(fields(packageName = ""), wallOffset = 0))
        assertNull(mapRecentTask(fields(packageName = "   "), wallOffset = 0))
    }

    @Test
    fun keepsTasksOfTheTargetUser() {
        val task = mapRecentTask(fields(userId = 10), wallOffset = 0, userId = 10)

        assertEquals("com.example.one", task?.packageName)
        assertNull(mapRecentTask(fields(userId = 0), wallOffset = 0, userId = 10))
    }

    @Test
    fun keepsAnAbsentLabelNull() {
        val task = mapRecentTask(fields(packageName = "com.example.one", label = null), wallOffset = 0)

        assertEquals("com.example.one", task?.packageName)
        assertNull(task?.label)
    }

    @Test
    fun mergesConsecutiveResumesOfTheSamePackage() {
        val switches = mergeForegroundSwitches(
            listOf(
                ForegroundResume("com.example.one", ".Main", 10L),
                ForegroundResume("com.example.one", ".Other", 20L),
                ForegroundResume("com.example.two", ".Main", 30L),
                ForegroundResume("com.example.two", ".Main", 40L),
                ForegroundResume("com.example.one", ".Main", 50L),
            ),
            ignoredActivities = emptySet(),
        )

        assertEquals(
            listOf(
                ForegroundSwitch("com.example.one", 10L),
                ForegroundSwitch("com.example.two", 30L),
                ForegroundSwitch("com.example.one", 50L),
            ),
            switches,
        )
    }

    @Test
    fun skipsIgnoredActivitiesWithoutBreakingTheMerge() {
        val switches = mergeForegroundSwitches(
            listOf(
                ForegroundResume("com.example.one", ".Main", 10L),
                ForegroundResume("com.example.two", ".Ignored", 20L),
                ForegroundResume("com.example.one", ".Main", 30L),
                ForegroundResume("com.example.two", ".Main", 40L),
            ),
            ignoredActivities = setOf("com.example.two/.Ignored"),
        )

        assertEquals(
            listOf(
                ForegroundSwitch("com.example.one", 10L),
                ForegroundSwitch("com.example.two", 40L),
            ),
            switches,
        )
    }

    @Test
    fun ignoresBlankPackages() {
        val switches = mergeForegroundSwitches(
            listOf(
                ForegroundResume("", ".Main", 10L),
                ForegroundResume("com.example.one", ".Main", 20L),
            ),
            ignoredActivities = emptySet(),
        )

        assertEquals(listOf(ForegroundSwitch("com.example.one", 20L)), switches)
    }

    @Test
    fun keepsOnlyTheNewestSwitches() {
        val resumes = (0 until ForegroundSwitches.MAX_SWITCHES + 500).map { index ->
            ForegroundResume("com.example.p$index", ".Main", index.toLong())
        }

        val switches = mergeForegroundSwitches(resumes, ignoredActivities = emptySet())

        assertEquals(ForegroundSwitches.MAX_SWITCHES, switches.size)
        assertEquals("com.example.p500", switches.first().packageName)
        assertEquals("com.example.p2499", switches.last().packageName)
        assertTrue(switches.zipWithNext().all { (older, newer) -> older.at < newer.at })
    }

    private fun fields(
        userId: Int = 0,
        taskId: Int = 1,
        packageName: String = "com.example.one",
        baseActivity: String? = null,
        topActivity: String? = null,
        label: String? = null,
        lastActiveTime: Long = 0L,
        running: Boolean = false,
    ): RecentTaskFields = RecentTaskFields(
        userId = userId,
        taskId = taskId,
        packageName = packageName,
        baseActivity = baseActivity,
        topActivity = topActivity,
        label = label,
        lastActiveTime = lastActiveTime,
        running = running,
    )
}
