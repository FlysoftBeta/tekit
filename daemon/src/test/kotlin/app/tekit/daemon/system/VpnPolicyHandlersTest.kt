package app.tekit.daemon.system

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnPolicyHandlersTest {
    @Test
    fun enablesTekitWithLockdownAndCanClearItsSelection() {
        val policy = TestPolicy()
        applyTekitVpnPolicy(true, policy) {}
        applyTekitVpnPolicy(false, policy) {}

        assertEquals(listOf(Endpoints.APP_PACKAGE to true, null to false), policy.writes)
    }

    @Test
    fun reappliesTekitPolicyToRecoverAndroidAuthorization() {
        val policy = TestPolicy(selected = Endpoints.APP_PACKAGE, locked = true)
        applyTekitVpnPolicy(true, policy) {}

        assertEquals(listOf(Endpoints.APP_PACKAGE to true), policy.writes)
    }

    @Test
    fun decliningAnotherProviderPreservesItForEitherRequestedState() {
        val policy = TestPolicy(selected = "other.vpn", locked = true)
        for (enabled in listOf(true, false)) {
            val failure = assertThrows(RpcException::class.java) { applyTekitVpnPolicy(enabled, policy) {} }
            assertEquals(ErrorCode.PERMISSION_DENIED, failure.code)
        }
        assertTrue(policy.writes.isEmpty())
    }

    @Test
    fun rechecksSelectionAfterTheAndroidRestrictionRead() {
        val policy = TestPolicy().apply { checkRestrictions = { selected = "other.vpn" } }

        val failure = assertThrows(RpcException::class.java) { applyTekitVpnPolicy(true, policy) {} }
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        assertTrue(policy.writes.isEmpty())
    }

    @Test
    fun aRestrictionOrDetachedAppSessionRefusesTheWrite() {
        val policy = TestPolicy().apply {
            checkRestrictions = { throw RpcException(ErrorCode.PERMISSION_DENIED, "Android administrator") }
        }
        val restricted = assertThrows(RpcException::class.java) { applyTekitVpnPolicy(true, policy) {} }
        assertEquals(ErrorCode.PERMISSION_DENIED, restricted.code)

        policy.checkRestrictions = {}
        val detached = assertThrows(RpcException::class.java) {
            applyTekitVpnPolicy(true, policy) { throw RpcException(ErrorCode.UNAVAILABLE, "Companion detached") }
        }
        assertEquals(ErrorCode.UNAVAILABLE, detached.code)
        assertTrue(policy.writes.isEmpty())
    }

    @Test
    fun activeSelectionAndLockdownMustBothReadBack() {
        val policy = TestPolicy().apply { settle = { _, _ -> } }
        val selection = assertThrows(RpcException::class.java) { applyTekitVpnPolicy(true, policy) {} }
        assertEquals(ErrorCode.INTERNAL, selection.code)

        policy.settle = { packageName, _ -> policy.selected = packageName }
        val lockdown = assertThrows(RpcException::class.java) { applyTekitVpnPolicy(true, policy) {} }
        assertEquals(ErrorCode.INTERNAL, lockdown.code)
    }

    @Test
    fun disablingAnEmptySelectionDoesNotChangeAndroidPolicy() {
        val policy = TestPolicy()
        applyTekitVpnPolicy(false, policy) {}
        assertTrue(policy.writes.isEmpty())
    }

    private class TestPolicy(var selected: String? = null, var locked: Boolean = false) : LiveVpnPolicy {
        val writes = mutableListOf<Pair<String?, Boolean>>()
        var checkRestrictions: () -> Unit = {}
        var settle: (String?, Boolean) -> Unit = { packageName, lockdown ->
            selected = packageName
            locked = lockdown
        }

        override fun selectedPackage(): String? = selected
        override fun lockdownMatches(enabled: Boolean): Boolean = locked == enabled
        override fun requireChangeAllowed() = checkRestrictions()
        override fun setAlwaysOn(packageName: String?, lockdown: Boolean): Boolean {
            writes += packageName to lockdown
            settle(packageName, lockdown)
            return true
        }
    }
}
