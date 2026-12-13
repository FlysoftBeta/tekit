package app.tekit.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recents and usage contract: the exact method names the App and the daemon share and the
 * strict shapes of their DTOs.
 */
class TasksWireTest {
    @Test
    fun methodNamesAreTheWireContract() {
        assertEquals("tasks.recent", Methods.TasksRecent.name)
        assertEquals("tasks.start", Methods.TasksStart.name)
        assertEquals("tasks.remove", Methods.TasksRemove.name)
        assertEquals("usage.foreground", Methods.UsageForeground.name)
    }

    @Test
    fun recentTasksRoundTrip() {
        val tasks = RecentTasks(
            listOf(
                RecentTask(
                    taskId = 17,
                    packageName = "com.example.one",
                    baseActivity = "com.example.one/.Main",
                    topActivity = null,
                    label = "One",
                    lastActiveAt = 1_700_000_000_000L,
                    running = true,
                ),
                RecentTask(
                    taskId = 18,
                    packageName = "com.example.two",
                    baseActivity = null,
                    topActivity = "com.example.two/.Top",
                    label = null,
                    lastActiveAt = 1_700_000_000_001L,
                    running = false,
                ),
            ),
        )

        val encoded = encodeJson(Methods.TasksRecent.result, tasks)

        assertEquals(tasks, Methods.TasksRecent.decodeResult(encoded))
    }

    @Test
    fun taskParamsRoundTrip() {
        val params = TaskParams(taskId = 17)

        assertEquals(
            params,
            Methods.TasksStart.decodeParams(encodeJson(Methods.TasksStart.params, params)),
        )
        assertEquals(
            params,
            Methods.TasksRemove.decodeParams(encodeJson(Methods.TasksRemove.params, params)),
        )
    }

    @Test
    fun recentTaskRequiresEveryField() {
        val missingPackage = runCatching {
            WireJson.json.decodeFromString(
                RecentTask.serializer(),
                """{"taskId":1,"baseActivity":null,"topActivity":null,"label":null,""" +
                    """"lastActiveAt":0,"running":false}""",
            )
        }
        val missingRunning = runCatching {
            WireJson.json.decodeFromString(
                RecentTask.serializer(),
                """{"taskId":1,"packageName":"com.example.one","baseActivity":null,""" +
                    """"topActivity":null,"label":null,"lastActiveAt":0}""",
            )
        }

        assertTrue("a missing package was accepted", missingPackage.exceptionOrNull() is SerializationException)
        assertTrue("a missing running flag was accepted", missingRunning.exceptionOrNull() is SerializationException)
    }

    @Test
    fun recentTaskRejectsUnknownField() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                RecentTask.serializer(),
                """{"taskId":1,"packageName":"com.example.one","baseActivity":null,""" +
                    """"topActivity":null,"label":null,"lastActiveAt":0,"running":false,"extra":1}""",
            )
        }

        assertTrue("an unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun taskParamsRequiresTaskId() {
        val result = runCatching {
            WireJson.json.decodeFromString(TaskParams.serializer(), """{"extra":1}""")
        }

        assertTrue("a missing taskId was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun foregroundSwitchesRoundTripWithNullFreeFields() {
        val switches = ForegroundSwitches(
            until = 1_700_000_000_000L,
            switches = listOf(
                ForegroundSwitch("com.example.one", 1_700_000_000_001L),
                ForegroundSwitch("com.example.two", 1_700_000_000_002L),
            ),
        )

        val encoded = encodeJson(Methods.UsageForeground.result, switches)

        assertEquals(switches, Methods.UsageForeground.decodeResult(encoded))
        assertEquals(2000, ForegroundSwitches.MAX_SWITCHES)
    }

    @Test
    fun foregroundSwitchesParamsRoundTrip() {
        val params = ForegroundSwitchesParams(
            since = 1_700_000_000_000L,
            ignoredActivities = listOf("com.example.one/.Main"),
        )

        val encoded = encodeJson(Methods.UsageForeground.params, params)

        assertEquals(params, Methods.UsageForeground.decodeParams(encoded))
    }

    @Test
    fun foregroundSwitchesParamsRequiresIgnoredActivities() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                ForegroundSwitchesParams.serializer(),
                """{"since":0}""",
            )
        }

        assertTrue("a missing list was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun foregroundSwitchesRequiresEveryField() {
        val result = runCatching {
            WireJson.json.decodeFromString(ForegroundSwitches.serializer(), """{"until":0}""")
        }

        assertTrue("a missing list was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun foregroundSwitchRejectsUnknownField() {
        val result = runCatching {
            WireJson.json.decodeFromString(
                ForegroundSwitch.serializer(),
                """{"packageName":"com.example.one","at":0,"extra":1}""",
            )
        }

        assertTrue("an unknown field was accepted", result.exceptionOrNull() is SerializationException)
    }

    @Test
    fun unitMethodsAcceptOnlyAnEmptyObject() {
        assertEquals(Unit, Methods.TasksRecent.decodeParams(JsonObject(emptyMap())))
        assertEquals(Unit, Methods.TasksStart.decodeResult(JsonObject(emptyMap())))
        assertEquals(Unit, Methods.TasksRemove.decodeResult(JsonObject(emptyMap())))
    }
}
