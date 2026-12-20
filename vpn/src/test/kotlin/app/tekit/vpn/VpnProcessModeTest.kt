package app.tekit.vpn

import android.os.ParcelFileDescriptor
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VpnProcessModeTest {
    @Test
    fun vpnDefaultsToDisabledWithoutABackhaul() {
        assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
        assertThrows(IllegalStateException::class.java) { VpnProcessMode.backhaul }
    }

    @Test
    fun disabledIsNotAnInstallableVpnMode() {
        assertThrows(IllegalArgumentException::class.java) {
            VpnProcessMode.install(VpnProcessMode.DISABLED, UnusedBackhaul)
        }
        assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
    }

    private object UnusedBackhaul : VpnBackhaul {
        override fun reportCoreTun(ready: Boolean, token: String?) = error("Unexpected report")
        override fun isReady(): Boolean = error("Unexpected readiness check")
        override fun forwarderAttached(): Boolean = error("Unexpected attachment check")
        override fun forwarderAttachFailed() = error("Unexpected attachment failure")
        override suspend fun offer(tun: ParcelFileDescriptor, token: String) = error("Unexpected offer")
        override fun take(): CompanionTunLease? = error("Unexpected take")
        override suspend fun withdraw() = error("Unexpected withdrawal")
        override fun resolve(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String? =
            error("Unexpected owner lookup")
    }
}
