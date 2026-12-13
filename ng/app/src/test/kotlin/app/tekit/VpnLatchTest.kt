package app.tekit

import app.tekit.vpn.VpnState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnLatchTest {
    private fun running() = VpnState.Running("127.0.0.1:9097", "secret", 9097)

    @Test
    fun `a user stop keeps the vpn down`() {
        val latch = VpnLatch(initialWanted = true)

        assertTrue(latch.requestStop())

        assertFalse(latch.wantsVpn)
        assertFalse(latch.observe(running(), VpnState.Stopped))
        assertFalse(latch.wantsVpn)
    }

    @Test
    fun `a user start re-arms the vpn`() {
        val latch = VpnLatch(initialWanted = false)

        assertTrue(latch.requestStart())

        assertTrue(latch.wantsVpn)
        assertFalse(latch.requestStart())
    }

    @Test
    fun `a stop the user did not request is a revocation`() {
        val latch = VpnLatch(initialWanted = true)

        assertTrue(latch.observe(running(), VpnState.Stopped))

        assertFalse(latch.wantsVpn)
    }

    @Test
    fun `a failed start that ends in stopped is still a revocation`() {
        val latch = VpnLatch(initialWanted = true)

        assertTrue(latch.observe(VpnState.Failed("boom"), VpnState.Stopped))

        assertFalse(latch.wantsVpn)
    }

    @Test
    fun `the initial stopped state is not a revocation`() {
        val latch = VpnLatch(initialWanted = true)

        assertFalse(latch.observe(VpnState.Stopped, VpnState.Stopped))

        assertTrue(latch.wantsVpn)
    }

    @Test
    fun `a requested stop does not clear a re-armed intent`() {
        val latch = VpnLatch(initialWanted = true)
        latch.requestStop()
        latch.requestStart()

        assertFalse(latch.observe(running(), VpnState.Stopped))

        assertTrue(latch.wantsVpn)
    }

    @Test
    fun `a successful start clears a pending stop marker`() {
        val latch = VpnLatch(initialWanted = true)
        latch.requestStop()
        latch.requestStart()
        latch.observe(VpnState.Starting, running())

        assertTrue(latch.observe(running(), VpnState.Stopped))
        assertFalse(latch.wantsVpn)
    }

    @Test
    fun `starting and running never clear the intent`() {
        val latch = VpnLatch(initialWanted = true)

        assertFalse(latch.observe(VpnState.Stopped, VpnState.Starting))
        assertFalse(latch.observe(VpnState.Starting, running()))

        assertTrue(latch.wantsVpn)
    }

    @Test
    fun `adopting the persisted intent replaces the process value`() {
        val latch = VpnLatch(initialWanted = true)

        latch.adopt(false)

        assertFalse(latch.wantsVpn)
        assertFalse(latch.observe(running(), VpnState.Stopped))
    }
}
