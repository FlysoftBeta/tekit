package app.tekit.vpn

import android.os.ParcelFileDescriptor
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class VpnProcessModeTest {
    @Test
    fun vpnDefaultsToDisabledWithoutABackhaul() {
        assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
        assertNull(VpnProcessMode.core)
        assertNull(VpnProcessMode.forwarder)
    }

    @Test
    fun coreInstallationKeepsItsBackhaulForTheLifetimeOfTheProcess() {
        val installation = VpnProcessMode.Installation()
        installation.installCore(UnusedCoreBackhaul)

        assertThrows(IllegalStateException::class.java) { installation.installCore(UnusedCoreBackhaul) }
        assertThrows(IllegalStateException::class.java) { installation.installForwarder(UnusedForwarderBackhaul) }
        assertEquals(VpnProcessMode.CORE, installation.mode)
        assertSame(UnusedCoreBackhaul, installation.core)
        assertNull(installation.forwarder)
    }

    @Test
    fun forwarderInstallationKeepsItsBackhaulForTheLifetimeOfTheProcess() {
        val installation = VpnProcessMode.Installation()
        installation.installForwarder(UnusedForwarderBackhaul)

        assertThrows(IllegalStateException::class.java) { installation.installForwarder(UnusedForwarderBackhaul) }
        assertThrows(IllegalStateException::class.java) { installation.installCore(UnusedCoreBackhaul) }
        assertEquals(VpnProcessMode.FORWARDER, installation.mode)
        assertSame(UnusedForwarderBackhaul, installation.forwarder)
        assertNull(installation.core)
    }

    private object UnusedCoreBackhaul : CoreBackhaul {
        override fun reportCoreTun(ready: Boolean, token: String?) = error("Unexpected report")
        override fun take(): CompanionTunLease? = error("Unexpected take")
        override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? =
            error("Unexpected owner lookup")
    }

    private object UnusedForwarderBackhaul : ForwarderBackhaul {
        override fun isReady(): Boolean = error("Unexpected readiness check")
        override fun forwarderAttached(): Boolean = error("Unexpected attachment check")
        override fun forwarderAttachFailed() = error("Unexpected attachment failure")
        override suspend fun offer(tun: ParcelFileDescriptor, token: String) = error("Unexpected offer")
        override suspend fun withdraw() = error("Unexpected withdrawal")
    }
}
