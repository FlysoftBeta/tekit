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
    fun acceptsDispatchedActivityResultsAndRejectsFailures() {
        for (result in listOf(0, 2, 3, 100)) {
            requireActivityStartAccepted("com.example/.Main", result)
        }
        for (result in listOf(-1, -2, -5, -6, 1, 4)) {
            try {
                requireActivityStartAccepted("com.example/.Main", result)
                fail("result $result should be rejected")
            } catch (failure: RpcException) {
                assertEquals(ErrorCode.INTERNAL, failure.code)
            }
        }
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
