package app.tekit.vpn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleLoginTest {
    @After
    fun endVpn() {
        VpnController.ended(null)
    }

    @Test
    fun tracksOutboundInstancesAcrossReloadsAndClearsOnStop() {
        VpnController.tailscaleLoginChanged(1, "tailnet", "https://login.example/first")
        VpnController.tailscaleLoginChanged(2, "tailnet", "https://login.example/second")
        VpnController.tailscaleLoginChanged(1, "tailnet", null)
        assertEquals(listOf(2L), VpnController.tailscaleLogins.value.map { it.id })

        VpnController.tailscaleLoginChanged(2, "tailnet", "https://login.example/refreshed")
        assertEquals("https://login.example/refreshed", VpnController.tailscaleLogins.value.single().url)

        VpnController.ended(null)
        assertTrue(VpnController.tailscaleLogins.value.isEmpty())
    }

    @Test
    fun acceptsHeadscaleHttpLinksAndRejectsNonWebIntents() {
        VpnController.tailscaleLoginChanged(1, "tailnet", "http://headscale.example:8080/register")
        VpnController.tailscaleLoginChanged(2, "tailnet", "intent://login.example/#Intent;end")
        assertEquals(listOf(1L), VpnController.tailscaleLogins.value.map { it.id })
    }
}
