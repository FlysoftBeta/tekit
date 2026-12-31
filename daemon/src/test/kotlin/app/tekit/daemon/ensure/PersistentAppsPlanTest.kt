package app.tekit.daemon.ensure

import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Test

class PersistentAppsPlanTest {
    @Test
    fun addsEveryDesiredPackageWhenTheListIsUnset() {
        val plan = PersistentAppsPlan.compute(
            current = null,
            desired = listOf("com.example.kept", "com.example.one"),
            added = emptySet(),
        )

        assertEquals(listOf("com.example.kept", "com.example.one"), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun anEntryTheUserAlreadyHasIsNotClaimedByTheEngine() {
        val plan = PersistentAppsPlan.compute(
            current = "com.example.kept,com.example.user",
            desired = listOf("com.example.kept", "com.example.user"),
            added = emptySet(),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun removesOnlyTheEntriesTheEngineAddedAndNoLongerWants() {
        val plan = PersistentAppsPlan.compute(
            current = "com.example.kept,com.example.old,com.example.user",
            desired = listOf("com.example.kept"),
            added = setOf("com.example.old"),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(listOf("com.example.old"), plan.stale)
    }

    @Test
    fun keepsAnAddedEntryWhileItIsStillDesired() {
        val plan = PersistentAppsPlan.compute(
            current = "com.example.kept,com.example.keep",
            desired = listOf("com.example.kept", "com.example.keep"),
            added = setOf("com.example.keep"),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun waitsForAnUpdatingPackageBeforeRestoringItsEntry() {
        val plan = PersistentAppsPlan.compute(
            current = null,
            desired = listOf(Endpoints.APP_PACKAGE, "com.example.one"),
            added = setOf(Endpoints.APP_PACKAGE),
            updating = setOf(Endpoints.APP_PACKAGE),
        )

        assertEquals(listOf("com.example.one"), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun normalizesDesiredDuplicatesAndBlankNames() {
        val plan = PersistentAppsPlan.compute(
            current = " com.example.kept ",
            desired = listOf("com.example.kept", " com.example.one ", "", "com.example.one"),
            added = setOf("  ", "com.example.one"),
        )

        assertEquals(listOf("com.example.one"), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun keepsAnExistingTekitEntry() {
        val plan = PersistentAppsPlan.compute(
            current = "com.example.user,app.tekit",
            desired = listOf(Endpoints.APP_PACKAGE),
            added = emptySet(),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun leavesAListWithoutTekitAlone() {
        val plan = PersistentAppsPlan.compute(
            current = "com.example.user",
            desired = emptyList(),
            added = emptySet(),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun keepsMainAndEngineeringModeAlongsideTheConfiguredApps() {
        val policy = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = false,
            allowBluetooth = false,
            vpnEnabled = false,
            alwaysRunApps = listOf("com.example.one", Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE),
        )

        assertEquals(
            listOf("com.example.one", Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE),
            persistentApps(policy),
        )
        assertEquals(
            listOf(Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE),
            persistentApps(policy.copy(alwaysRunApps = emptyList())),
        )
    }
}
