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
    fun removesTekitWhoeverAddedIt() {
        val plan = PersistentAppsPlan.compute(
            current = "com.example.user,app.tekit",
            desired = emptyList(),
            added = emptySet(),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(listOf("app.tekit"), plan.stale)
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
    fun theEngineeringModeIsAlwaysKeptAndTekitNever() {
        val policy = DevicePolicy(
            usbDebugging = false,
            allowDocumentsUi = false,
            allowBluetooth = false,
            vpnEnabled = false,
            autoActivation = true,
            alwaysRunApps = listOf("com.example.one", Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE),
            assistantEnabled = true,
        )

        assertEquals(listOf("com.example.one", Endpoints.ENGINEER_MODE_PACKAGE), persistentApps(policy))
        assertEquals(
            listOf(Endpoints.ENGINEER_MODE_PACKAGE),
            persistentApps(policy.copy(alwaysRunApps = emptyList())),
        )
    }
}
