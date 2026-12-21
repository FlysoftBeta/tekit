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
        assertFalse(VpnProcessMode.coreAllowed())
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
        assertThrows(IllegalStateException::class.java) { installation.installForwarder(UnusedForwarderBackhaul) }
        assertEquals(VpnProcessMode.CORE, installation.mode)
        assertSame(UnusedCoreBackhaul, installation.core)
        assertNull(installation.forwarder)
    }

    @Test
    fun coreAuthorityFollowsCurrentGrantAndRevocation() {
        val installation = VpnProcessMode.Installation()
        var allowed = false
        installation.installCore(UnusedCoreBackhaul) { allowed }

        assertFalse(installation.coreAllowed())
        allowed = true
        assertTrue(installation.coreAllowed())
        allowed = false
        assertFalse(installation.coreAllowed())
        assertEquals(VpnProcessMode.CORE, installation.mode)
        assertSame(UnusedCoreBackhaul, installation.core)
    }

    @Test
    fun failedAuthorityReadDeniesCoreUntilTheReadRecovers() {
        val installation = VpnProcessMode.Installation()
        var failRead = false
        installation.installCore(UnusedCoreBackhaul) {
            if (failRead) throw IOException("authority unavailable")
            true
        }

        assertTrue(installation.coreAllowed())
        failRead = true
        assertFalse(installation.coreAllowed())
        failRead = false
        assertTrue(installation.coreAllowed())
    }

    @Test
    fun forwarderInstallationKeepsItsBackhaulForTheLifetimeOfTheProcess() {
        val installation = VpnProcessMode.Installation()
        installation.installForwarder(UnusedForwarderBackhaul)

        assertThrows(IllegalStateException::class.java) { installation.installForwarder(UnusedForwarderBackhaul) }
        assertThrows(IllegalStateException::class.java) {
            installation.installCore(UnusedCoreBackhaul) { true }
        }
        assertEquals(VpnProcessMode.FORWARDER, installation.mode)
        assertFalse(installation.coreAllowed())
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
