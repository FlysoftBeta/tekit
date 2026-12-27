package app.tekit.maintenance

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualUninstallTest {
    @Test
    fun aReopenedConsoleCanRetryItsOutstandingSystemPrompt() {
        val operation = ManualUninstall()
        operation.start(listOf("first.app", Endpoints.APP_PACKAGE, "second.app"))
        val original = checkNotNull(operation.openPrompt("first.app", expectedAttempt = null))
        assertNull(operation.openPrompt("first.app", expectedAttempt = null))

        val resumed = checkNotNull(operation.openPrompt("first.app", expectedAttempt = original))
        assertNotEquals(original, resumed)
        operation.promptReturned(original)
        assertEquals(listOf("first.app", "second.app"), operation.state.value.packages)

        operation.promptReturned(resumed)
        assertEquals(listOf("second.app"), operation.state.value.packages)
        operation.promptReturned(checkNotNull(operation.openPrompt("second.app", expectedAttempt = null)))
        assertFalse(operation.state.value.active)
        assertTrue(operation.state.value.finished)
    }

    @Test
    fun anUnopenedSystemPromptLeavesTheCurrentPackagePending() {
        val operation = ManualUninstall()
        operation.start(listOf("first.app", "first.app"))
        val attempt = checkNotNull(operation.openPrompt("first.app", expectedAttempt = null))
        operation.promptFailed(attempt)
        operation.promptReturned(attempt)

        assertEquals(ManualUninstallState(packages = listOf("first.app")), operation.state.value)
    }
}
