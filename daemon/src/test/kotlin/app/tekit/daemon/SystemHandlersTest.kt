package app.tekit.daemon

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class SystemHandlersTest {
    @Test
    fun acceptsFlattenedComponents() {
        for (component in listOf(
            "com.iflytek.mdmadmin/.ui.LoginActivity",
            "com.example/com.example.MainActivity",
            "a/b",
        )) {
            assertEquals(component, requireActivityComponent(component))
        }
    }

    @Test
    fun startsActivitiesAsTheTargetUser() {
        assertEquals(
            listOf(
                "/system/bin/am",
                "start",
                "-W",
                "-n",
                "com.example/.Main",
                "--user",
                "10",
            ),
            startActivityArguments("com.example/.Main", 10),
        )
    }

    @Test
    fun rejectsBlankComponents() {
        for (component in listOf("", " ", "\t\n")) {
            assertRejected(component)
        }
    }

    @Test
    fun rejectsComponentsWithoutExactlyOneSeparator() {
        for (component in listOf(
            "com.example.MainActivity",
            "com.example/.MainActivity/extra",
            "com.example//.MainActivity",
            "/",
            "com.example/",
            "/.MainActivity",
        )) {
            assertRejected(component)
        }
    }

    @Test
    fun rejectsComponentsWithWhitespace() {
        for (component in listOf(
            "com.example/.Main Activity",
            "com.example / .MainActivity",
            "com.example/.Main\tActivity",
        )) {
            assertRejected(component)
        }
    }

    private fun assertRejected(component: String) {
        try {
            requireActivityComponent(component)
            fail("component '$component' should be rejected")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        }
    }
}
