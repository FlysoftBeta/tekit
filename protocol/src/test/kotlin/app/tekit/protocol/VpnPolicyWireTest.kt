package app.tekit.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VpnPolicyWireTest {
    @Test
    fun theCallerSuppliesOnlyThePolicySwitch() {
        val payload = JsonObject(mapOf("enabled" to JsonPrimitive(true)))
        for (method in listOf(Methods.MainUserVpnPolicy, Methods.ProfileVpnPolicy)) {
            assertEquals(VpnPolicyParams(true), method.decodeParams(payload))
            for ((key, value) in mapOf("userId" to JsonPrimitive(10), "packageName" to JsonPrimitive("other.vpn"))) {
                val invalid = JsonObject(payload + (key to value))
                val error = assertThrows(RpcException::class.java) { method.decodeParams(invalid) }
                assertEquals(ErrorCode.BAD_REQUEST, error.code)
            }
        }
        assertEquals("mainVpn.setPolicy", Methods.MainUserVpnPolicy.name)
        assertEquals("profileVpn.setPolicy", Methods.ProfileVpnPolicy.name)
    }
}
