package app.tekit

import app.tekit.maintenance.TeardownRequest
import app.tekit.maintenance.replyTimeoutMs
import app.tekit.protocol.Methods
import app.tekit.protocol.TeardownStep
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TeardownParamsTest {
    @Test
    fun mapsEveryStepAndUnionsTheMdmScopeWithTheManagedApps() {
        val params =
            TeardownRequest.params(
                AppState(
                    managedApps = listOf("com.example.one", "com.example.two"),
                    mdmScope = listOf("com.example.two", "com.example.scope"),
                ),
            )

        assertEquals(TeardownStep.entries, params.steps)
        assertEquals(listOf("com.example.one", "com.example.two"), params.managedApps)
        assertEquals(
            listOf("com.example.two", "com.example.scope", "com.example.one"),
            params.mdmPackages,
        )
    }

    @Test
    fun anEmptyStateStillSendsEveryStep() {
        val params = TeardownRequest.params(AppState())

        assertEquals(TeardownStep.entries, params.steps)
        assertEquals(emptyList<String>(), params.managedApps)
        assertEquals(emptyList<String>(), params.mdmPackages)
    }

    @Test
    fun existingStateRequiresOptInToActionKeyTeardown() {
        val state = AppStateCodec.decode("""{"version":${AppStateCodec.CURRENT_VERSION},"config":{}}""")

        assertNull(TeardownRequest.actionKeyParams(state))
        assertFalse(TeardownRequest.params(state).fromActionKey)
    }

    @Test
    fun actionKeyOptInPersistsAndMarksTheTeardownRequest() {
        val configured = AppState(config = AppConfig(allowActionKeyUninstall = true))
        val state = AppStateCodec.decode(AppStateCodec.encode(configured))

        assertEquals(
            TeardownRequest.params(state).copy(fromActionKey = true),
            TeardownRequest.actionKeyParams(state),
        )
    }

    @Test
    fun replyBudgetCoversEveryUninstallIncludingSelf() {
        val plan = TeardownRequest.params(AppState(managedApps = listOf("com.example.one", "com.example.two")))

        assertEquals(30_000L + 3 * Methods.PACKAGE_UNINSTALL_WAIT_MS, plan.replyTimeoutMs())
        assertEquals(30_000L, plan.copy(steps = listOf(TeardownStep.SYSTEM)).replyTimeoutMs())
    }
}
