package app.tekit.vpn

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.net.InetSocketAddress
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnProcessModeTest {
    @Test
    fun vpnDefaultsToDisabledWithoutABackhaul() {
        assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
        assertFalse(VpnProcessMode.serviceAllowed())
        assertNull(VpnProcessMode.core)
        assertNull(VpnProcessMode.forwarder)
    }

    @Test
    fun coreInstallationKeepsItsBackhaulForTheLifetimeOfTheProcess() {
        val installation = VpnProcessMode.Installation()
        installation.installCore(UnusedCoreBackhaul) { false }

        assertThrows(IllegalStateException::class.java) {
            installation.installCore(UnusedCoreBackhaul) { true }
        }
        assertThrows(IllegalStateException::class.java) {
            installation.installForwarder(UnusedForwarderBackhaul) { true }
        }
        assertEquals(VpnProcessMode.CORE, installation.mode)
        assertSame(UnusedCoreBackhaul, installation.core)
        assertNull(installation.forwarder)
    }

    @Test
    fun coreEligibilityFollowsTheCurrentAppDecision() {
        val installation = VpnProcessMode.Installation()
        var allowed = false
        installation.installCore(UnusedCoreBackhaul) { allowed }

        assertFalse(installation.serviceAllowed())
        allowed = true
        assertTrue(installation.serviceAllowed())
        allowed = false
        assertFalse(installation.serviceAllowed())
        assertEquals(VpnProcessMode.CORE, installation.mode)
        assertSame(UnusedCoreBackhaul, installation.core)
    }

    @Test
    fun forwarderFollowsLocalPolicyAndTheLivePrimaryConnection() {
        val installation = VpnProcessMode.Installation()
        var ready = false
        var failRead = false
        var connected = false
        val backhaul = object : ForwarderBackhaul by UnusedForwarderBackhaul {
            override fun isReady(): Boolean = connected
        }
        installation.installForwarder(backhaul) {
            if (failRead) throw IOException("policy unavailable")
            ready
        }

        assertFalse(installation.serviceAllowed())
        ready = true
        assertFalse(installation.serviceAllowed())
        connected = true
        assertTrue(installation.serviceAllowed())
        connected = false
        assertFalse(installation.serviceAllowed())
        connected = true
        failRead = true
        assertFalse(installation.serviceAllowed())
        failRead = false
        assertTrue(installation.serviceAllowed())
        ready = false
        assertFalse(installation.serviceAllowed())
    }

    @Test
    fun forwarderInstallationKeepsItsBackhaulForTheLifetimeOfTheProcess() {
        val installation = VpnProcessMode.Installation()
        installation.installForwarder(UnusedForwarderBackhaul) { true }

        assertThrows(IllegalStateException::class.java) {
            installation.installForwarder(UnusedForwarderBackhaul) { false }
        }
        assertThrows(IllegalStateException::class.java) {
            installation.installCore(UnusedCoreBackhaul) { true }
        }
        assertEquals(VpnProcessMode.FORWARDER, installation.mode)
        assertSame(UnusedForwarderBackhaul, installation.forwarder)
        assertNull(installation.core)
    }

    private object UnusedCoreBackhaul : CoreBackhaul {
        override val companionSessionIds = flowOf<Long?>(null)
        override fun reportCoreTun(ready: Boolean, token: String?) = error("Unexpected report")
        override fun take(sessionId: Long): CompanionTunLease? = error("Unexpected take")
        override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? =
            error("Unexpected owner lookup")
    }

    private object UnusedForwarderBackhaul : ForwarderBackhaul {
        override fun isReady(): Boolean = error("Unexpected readiness check")
        override fun forwarderAttached(): Boolean = error("Unexpected attachment check")
        override suspend fun offer(tun: ParcelFileDescriptor, token: String): Boolean = error("Unexpected offer")
        override suspend fun withdraw(token: String) = error("Unexpected withdrawal")
    }
}
