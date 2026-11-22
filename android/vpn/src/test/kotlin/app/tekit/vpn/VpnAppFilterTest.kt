package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnAppFilterTest {
    @Test
    fun proxiesTheTwoMdmAppsOnly() {
        assertEquals(
            listOf("com.iflytek.mdmstore", "com.iflytek.mdmservice"),
            vpnAllowedPackages(),
        )
    }
}
