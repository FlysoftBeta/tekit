package app.tekit.daemon

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HydrationPackageRestoreTest {
    @Test
    fun missingCatalogueRowPreventsAllWritesAndCompletion() {
        val events = mutableListOf<String>()
        val restore = HydrationPackageRestore(
            hasRow = { it == "app.available" },
            restoreVisibility = { events += it },
        )

        val result = restore.apply(listOf("app.available", "app.missing")) { events += "complete" }

        assertEquals(emptyList<String>(), events)
        assertEquals("hydrate_catalogue", result.failures.single().step)
        assertEquals(ErrorCode.NOT_FOUND, result.failures.single().error.code)
    }

    @Test
    fun restoreFailureKeepsCompletionPendingAndRetryCanSettleIt() {
        val visible = mutableSetOf<String>()
        var available = false
        var completed = 0
        val targets = listOf("app.first", "app.second")
        val restore = HydrationPackageRestore(
            hasRow = { true },
            restoreVisibility = {
                if (it == "app.second" && !available) {
                    throw RpcException(ErrorCode.DISCONNECTED, "package service disconnected")
                }
                visible += it
            },
        )

        val partial = restore.apply(targets) { completed++ }

        assertEquals(setOf("app.first"), visible)
        assertEquals("hydrate_apps", partial.failures.single().step)
        assertEquals(ErrorCode.DISCONNECTED, partial.failures.single().error.code)
        assertEquals(0, completed)

        available = true
        val settled = restore.apply(targets) { completed++ }

        assertEquals(targets.toSet(), visible)
        assertTrue(settled.failures.isEmpty())
        assertEquals(1, completed)
    }
}
