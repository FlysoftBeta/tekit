package app.tekit.daemon.companion

import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CompanionRemoveTargetsTest {
    @Test
    fun onlyTekitItselfIsTheMainSideMdmAndWhitelistTarget() {
        assertEquals(listOf(Endpoints.APP_PACKAGE), CompanionRemoveTargets.selfPackages)
        assertFalse(CompanionRemoveTargets.selfPackages.contains("com.example.managed"))
        assertFalse(CompanionRemoveTargets.selfPackages.contains("com.iflytek.mdmservice"))
    }

    @Test
    fun onlyTekitsHelperPolicyRowsAreRemoved() {
        assertEquals(
            listOf(HelperPolicyStore.USB_ADB_DEVICE, HelperPolicyStore.BLUETOOTH_DEVICE),
            CompanionRemoveTargets.helperPolicyDevices,
        )
    }

    @Test
    fun persistentAppsKeepTekitsEntriesAndTheMainPolicyApps() {
        assertEquals(
            listOf(
                Endpoints.APP_PACKAGE,
                Endpoints.ENGINEER_MODE_PACKAGE,
                "com.example.policy",
            ),
            CompanionRemoveTargets.persistentApps(
                listOf(" com.example.policy ", "", "com.example.policy"),
            ),
        )
    }

    @Test
    fun persistentAppsWithoutAPolicyStillRemoveTekitsOwnEntries() {
        assertEquals(
            listOf(Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE),
            CompanionRemoveTargets.persistentApps(emptyList()),
        )
    }
}
