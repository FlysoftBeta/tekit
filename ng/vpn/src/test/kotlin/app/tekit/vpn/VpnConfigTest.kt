package app.tekit.vpn

import app.tekit.rewriter.LocalPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnConfigTest {
    @Test
    fun mapsEveryFieldOntoTheRewriterPolicy() {
        val localPolicy = LocalPolicy(teaManage = true)
        val policy = VpnConfig(
            findProcess = true,
            blockTelemetry = true,
            useLocalPolicy = true,
            localPolicy = localPolicy,
            localAdmin = true,
        ).toPolicy()

        assertTrue(policy.blockTelemetry)
        assertTrue(policy.useLocalPolicy)
        assertEquals(localPolicy, policy.localPolicy)
        assertTrue(policy.localAdmin)
        assertEquals(emptyList<String>(), policy.hiddenPackages)
    }

    @Test
    fun mergesTheHiddenManagedAndPendingPackages() {
        val policy = VpnConfig(
            hiddenPackages = listOf(" com.extra ", "com.managed"),
            managedApps = listOf("com.managed", " com.other "),
            pendingInstalls = setOf("com.pending"),
        ).toPolicy()

        assertEquals(
            listOf("com.extra", "com.managed", "com.other", "com.pending"),
            policy.hiddenPackages,
        )
        assertFalse(policy.localAdmin)
    }
}
