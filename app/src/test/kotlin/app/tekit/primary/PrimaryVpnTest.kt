package app.tekit.primary

import app.tekit.primary.apps.PendingInstalls
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.DisplayState
import app.tekit.vpn.VpnStateSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrimaryVpnTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 5_000)
    fun serviceAdmissionFollowsSettledIntentAuthorityAndCurrentAndroidPolicy() = runBlocking {
        var state = AppState()
        val store = AppStateStore(temp.root.resolve("app-state.json"))
        val record = PrimaryState(store, this, { state }, { next, _ -> state = next }) { error(it) }
        var hasAuthority = true
        var policyReady = true
        val vpn = PrimaryVpn(
            scope = this,
            record = record,
            hasManagementAuthority = { hasAuthority },
            isPolicyReady = { policyReady },
            updateConfig = { error("unexpected configuration update") },
            requestReload = { error("unexpected kernel reload") },
            reportError = { error(it) },
        )

        assertFalse(vpn.canRun())
        record.start {}
        assertNull(record.awaitLoad())
        assertFalse(vpn.canRun())

        assertNull(record.prepareSettings(null, installCompanion = false))
        assertTrue(vpn.canRun())

        policyReady = false
        assertFalse(vpn.canRun())
        assertTrue(vpn.canRecover())
        policyReady = true
        assertTrue(vpn.canRun())

        hasAuthority = false
        assertFalse(vpn.canRun())
        assertFalse(vpn.canRecover())
        hasAuthority = true
        assertTrue(vpn.canRun())

        record.persist { it.copy(vpnWanted = false) }
        assertFalse(vpn.canRun())
        assertFalse(vpn.canRecover())
        record.persist { it.copy(vpnWanted = true) }
        assertTrue(vpn.canRun())
    }

    @Test
    fun firstSettledRecordPublishesVpnConfigAndLaterWritesRefreshItWhenNeeded() {
        runBlocking {
            val initial = AppState()
            var state = initial
            val store = AppStateStore(temp.root.resolve("app-state.json"))
            val record = PrimaryState(store, this, { state }, { next, _ -> state = next }) { error(it) }
            val vpn = PrimaryVpn(
                scope = this,
                record = record,
                hasManagementAuthority = { true },
                isPolicyReady = { true },
                updateConfig = { error("unexpected configuration update") },
                requestReload = { error("unexpected kernel reload") },
                reportError = { error(it) },
            )
            val previousConfig = VpnStateSource.config.value
            val pendingPackage = "sample.pending.install"
            try {
                VpnStateSource.publish(null)
                val installerPending = initial.copy(installerConfigPending = true)
                vpn.onStatePublished(initial, installerPending, initial = true)
                vpn.refreshConfig(installerPending)
                assertNull(VpnStateSource.config.value)

                vpn.onStatePublished(installerPending, initial, initial = false)
                val initialConfig = checkNotNull(VpnStateSource.config.value)

                PendingInstalls.add(pendingPackage)
                val densityChanged = initial.copy(display = DisplayState(targetDensity = 160))
                vpn.onStatePublished(initial, densityChanged, initial = false)
                assertSame(initialConfig, VpnStateSource.config.value)

                vpn.refreshConfig(densityChanged)
                assertEquals(setOf(pendingPackage), VpnStateSource.config.value?.pendingInstalls)

                val disabled = densityChanged.copy(vpnWanted = false)
                vpn.onStatePublished(densityChanged, disabled, initial = false)
                assertNull(VpnStateSource.config.value)
            } finally {
                PendingInstalls.remove(pendingPackage)
                VpnStateSource.publish(previousConfig)
            }
        }
    }
}
