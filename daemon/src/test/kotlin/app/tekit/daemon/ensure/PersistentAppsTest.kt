package app.tekit.daemon.ensure

import app.tekit.daemon.system.reconcilePersistentAppList
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersistentAppsTest {
    @Test
    fun aFreshDaemonReconcilesManagedEntriesAndPreservesUnmanagedEntries() {
        val policy = managedPolicy(configured = listOf(ENABLED, UNMANAGED))
        assertEquals(setOf(ENABLED, Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE), policy.desired)

        val result = reconcile(
            policy,
            "$UNMANAGED,$DISABLED,${Endpoints.APP_PACKAGE},${Endpoints.ENGINEER_MODE_PACKAGE}",
        )

        assertEquals("$UNMANAGED,${Endpoints.APP_PACKAGE},${Endpoints.ENGINEER_MODE_PACKAGE},$ENABLED", result)
        assertNull(reconcile(policy, result))
    }

    @Test
    fun replacingAnApkKeepsItsMissingEntryOffTheList() {
        val policy = managedPolicy(configured = listOf(ENABLED))
        assertNull(reconcile(policy, fixedEntries, updating = setOf(ENABLED)))
        assertEquals("$fixedEntries,$ENABLED", reconcile(policy, fixedEntries))
    }

    @Test
    fun aStalePolicyDoesNotReaddAnUninstalledApp() {
        val policy = managedPolicy(configured = listOf(ENABLED))
        assertNull(reconcile(policy, fixedEntries, canAdd = { it != ENABLED }))
    }

    @Test
    fun anEmptyManagedScopeMaintainsOnlyTheFixedPackages() {
        val policy = PersistentAppsPolicy.from(devicePolicy(listOf(UNMANAGED)), emptyList(), emptySet())
        assertEquals(PersistentAppsPolicy.FIXED, policy.scope)
        assertEquals("$UNMANAGED,$fixedEntries", reconcile(policy, UNMANAGED))
    }

    @Test
    fun basePolicyCanDisableASettingItPreviouslyEnabled() {
        val first = PersistentAppsPolicy.from(devicePolicy(listOf(ENABLED)), null, emptySet())
        val second = PersistentAppsPolicy.from(devicePolicy(emptyList()), null, first.scope)
        assertEquals("$fixedEntries,$UNMANAGED", reconcile(second, "$fixedEntries,$ENABLED,$UNMANAGED"))
    }

    private fun managedPolicy(configured: List<String>): PersistentAppsPolicy =
        PersistentAppsPolicy.from(devicePolicy(configured), listOf(ENABLED, DISABLED), emptySet())

    private fun reconcile(
        policy: PersistentAppsPolicy,
        current: String?,
        updating: Set<String> = emptySet(),
        canAdd: (String) -> Boolean = { true },
    ): String? = reconcilePersistentAppList(current, policy.scope - policy.desired, policy.desired, updating, canAdd)

    private fun devicePolicy(configured: List<String>) = DevicePolicy(
        usbDebugging = false,
        allowDocumentsUi = false,
        allowBluetooth = false,
        vpnEnabled = true,
        alwaysRunApps = configured,
    )

    private val fixedEntries = "${Endpoints.APP_PACKAGE},${Endpoints.ENGINEER_MODE_PACKAGE}"

    private companion object {
        const val ENABLED = "com.example.enabled"
        const val DISABLED = "com.example.disabled"
        const val UNMANAGED = "com.example.unmanaged"
    }
}
