package app.tekit.runtime

import app.tekit.rewriter.LocalPolicy
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.LocalPolicyConfig
import app.tekit.vpn.VpnConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnConfigMappingTest {
    @Test
    fun mapsConfigFlagsAndLocalPolicy() {
        val state =
            AppState(
                config =
                    AppConfig(
                        blockTelemetry = false,
                        useLocalPolicy = false,
                        localPolicy =
                            LocalPolicyConfig(
                                teaManage = false,
                                userStrategy = true,
                                devStrategy = false,
                                wobSite = true,
                                appSite = false,
                            ),
                        findProcess = true,
                    ),
            )

        val config = vpnConfigOf(state, emptySet())

        assertEquals(
            VpnConfig(
                findProcess = true,
                blockTelemetry = false,
                useLocalPolicy = false,
                localPolicy =
                    LocalPolicy(
                        teaManage = false,
                        userStrategy = true,
                        devStrategy = false,
                        wobSite = true,
                        appSite = false,
                    ),
                hiddenPackages = emptyList(),
                managedApps = emptyList(),
                pendingInstalls = emptySet(),
            ),
            config,
        )
    }

    @Test
    fun unionsManagedAndPendingPackages() {
        val state = AppState(managedApps = listOf("com.example.one", "com.example.two"))
        val pending = setOf("com.example.two", "com.example.pending")

        val config = vpnConfigOf(state, pending)

        assertEquals(listOf("com.example.one", "com.example.two"), config.managedApps)
        assertEquals(pending, config.pendingInstalls)
        assertEquals(
            setOf("com.example.one", "com.example.two", "com.example.pending"),
            config.hiddenPackages.toSet(),
        )
        assertEquals(listOf("com.example.one", "com.example.two"), config.hiddenPackages.take(2))
    }

    @Test
    fun theDefaultStateEnablesTelemetryBlockingAndTheLocalPolicy() {
        val config = vpnConfigOf(AppState(), emptySet())

        assertTrue(config.blockTelemetry)
        assertTrue(config.useLocalPolicy)
        assertEquals(
            LocalPolicy(
                teaManage = true,
                userStrategy = true,
                devStrategy = true,
                wobSite = true,
                appSite = true,
            ),
            config.localPolicy,
        )
        assertTrue(config.hiddenPackages.isEmpty())
        assertTrue(config.pendingInstalls.isEmpty())
    }

    @Test
    fun aNotHydratedStatePublishesNoConfiguration() {
        assertNull(vpnConfigForState(AppState(notHydrated = true), emptySet()))
        assertNotNull(vpnConfigForState(AppState(), emptySet()))
    }
}
