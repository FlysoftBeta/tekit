package app.tekit.vpn

import org.junit.Assert.assertFalse
import org.junit.Test

class ForwarderBackhaulTest {
    @Test
    fun `the default backhaul does not allow a forwarder TUN`() {
        assertFalse(ForwarderBackhaulRegistry.backhaul.isAvailable())
    }
}
