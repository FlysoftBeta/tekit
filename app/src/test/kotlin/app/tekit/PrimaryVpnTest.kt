package app.tekit

import app.tekit.primary.PrimaryState
import app.tekit.primary.PrimaryVpn
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.DisplayState
import app.tekit.vpn.VpnStateSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrimaryVpnTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun unrelatedRecordWritesKeepThePublishedConfigAndPendingInstallsCanRefreshIt() {
        runBlocking {
            val initial = AppState()
            var state = initial
            val store = AppStateStore(temp.root.resolve("app-state.json"))
            val record = PrimaryState(store, this, { state }, { next, _ -> state = next }) { error(it) }
            val vpn = PrimaryVpn(this, record) { error(it) }
            val previousConfig = VpnStateSource.config.value
            val pendingPackage = "sample.pending.install"
            try {
                vpn.onStatePublished(initial, initial, initial = true)
                val initialConfig = checkNotNull(vpn.config.value)
                assertEquals(initialConfig, VpnStateSource.config.value)

                PendingInstalls.add(pendingPackage)
                val densityChanged = initial.copy(display = DisplayState(targetDensity = 160))
                vpn.onStatePublished(initial, densityChanged, initial = false)
                assertSame(initialConfig, vpn.config.value)

                vpn.refreshConfig(densityChanged)
                assertEquals(setOf(pendingPackage), vpn.config.value?.pendingInstalls)

                val disabled = densityChanged.copy(vpnWanted = false)
                vpn.onStatePublished(densityChanged, disabled, initial = false)
                assertNull(VpnStateSource.config.value)
                assertEquals(setOf(pendingPackage), vpn.config.value?.pendingInstalls)
            } finally {
                PendingInstalls.remove(pendingPackage)
                VpnStateSource.publish(previousConfig)
            }
        }
    }
}
