package app.tekit

import app.tekit.protocol.TeardownStep
import app.tekit.state.AppState
import org.junit.Assert.assertEquals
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
}
