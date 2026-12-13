package app.tekit.daemon.ensure

import org.junit.Assert.assertEquals
import org.junit.Test

class PersistentAppsPlanTest {
    @Test
    fun addsEveryDesiredPackageWhenTheListIsUnset() {
        val plan = PersistentAppsPlan.compute(
            current = null,
            desired = listOf("app.tekit", "com.example.one"),
            added = emptySet(),
        )

        assertEquals(listOf("app.tekit", "com.example.one"), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun anEntryTheUserAlreadyHasIsNotClaimedByTheEngine() {
        val plan = PersistentAppsPlan.compute(
            current = "app.tekit,com.example.user",
            desired = listOf("app.tekit", "com.example.user"),
            added = emptySet(),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun removesOnlyTheEntriesTheEngineAddedAndNoLongerWants() {
        val plan = PersistentAppsPlan.compute(
            current = "app.tekit,com.example.old,com.example.user",
            desired = listOf("app.tekit"),
            added = setOf("com.example.old"),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(listOf("com.example.old"), plan.stale)
    }

    @Test
    fun keepsAnAddedEntryWhileItIsStillDesired() {
        val plan = PersistentAppsPlan.compute(
            current = "app.tekit,com.example.keep",
            desired = listOf("app.tekit", "com.example.keep"),
            added = setOf("com.example.keep"),
        )

        assertEquals(emptyList<String>(), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun normalizesDesiredDuplicatesAndBlankNames() {
        val plan = PersistentAppsPlan.compute(
            current = " app.tekit ",
            desired = listOf("app.tekit", " com.example.one ", "", "com.example.one"),
            added = setOf("  ", "com.example.one"),
        )

        assertEquals(listOf("com.example.one"), plan.missing)
        assertEquals(emptyList<String>(), plan.stale)
    }

    @Test
    fun anEmptyPolicyStillWantsTekit() {
        val plan = PersistentAppsPlan.compute(
            current = null,
            desired = listOf("app.tekit"),
            added = setOf("com.example.old"),
        )

        assertEquals(listOf("app.tekit"), plan.missing)
        assertEquals(listOf("com.example.old"), plan.stale)
    }
}
