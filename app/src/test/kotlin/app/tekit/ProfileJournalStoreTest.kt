package app.tekit

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileJournalStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun missingJournalLoadsNoneWithoutWriting() {
        val file = journalFile()

        assertEquals(ProfileJournal.none(), ProfileJournalStore(file).load())
        assertFalse(file.exists())
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun recordRoundTrips() {
        val file = journalFile()
        val journal = ProfileJournal(
            phase = ProfileJournalPhase.HANDED_OFF,
            profileUserId = 10,
            managedVersionCode = 42,
            managedVersionName = "2.0.0",
            parentUserId = 0,
            updatedAt = 1_700_000_000_000L,
        )
        val store = ProfileJournalStore(file)
        assertFalse(store.exists())

        store.save(journal)

        assertTrue(store.exists())
        assertEquals(journal, ProfileJournalStore(file).load())
    }

    @Test
    fun updatePersistsAndReturnsTheNewJournal() {
        val file = journalFile()
        val store = ProfileJournalStore(file)
        store.save(ProfileJournal(phase = ProfileJournalPhase.PREPARED))

        val updated = store.update { journal ->
            journal.copy(
                phase = ProfileJournalPhase.ACTIVATION_REQUESTED,
                profileUserId = 10,
                managedVersionCode = 42,
                updatedAt = 1_700_000_000_000L,
            )
        }

        assertEquals(ProfileJournalPhase.ACTIVATION_REQUESTED, updated.phase)
        assertEquals(10, updated.profileUserId)
        assertEquals(updated, store.load())
    }

    @Test
    fun malformedJournalLoadsNoneWithoutCrashing() {
        val file = journalFile()
        file.writeText("{ this is not json")

        assertEquals(ProfileJournal.none(), ProfileJournalStore(file).load())
    }

    @Test
    fun unknownVersionLoadsNoneWithoutCrashing() {
        val file = journalFile()
        file.writeText("""{"version":99,"phase":"HANDED_OFF"}""")

        assertEquals(ProfileJournal.none(), ProfileJournalStore(file).load())
    }

    @Test
    fun repeatedSavesReplaceTheRecordAndLeaveNoTempFile() {
        val file = journalFile()
        val store = ProfileJournalStore(file)
        store.save(ProfileJournal(phase = ProfileJournalPhase.PREPARED, profileUserId = 10))
        val final = ProfileJournal(
            phase = ProfileJournalPhase.HANDED_OFF,
            profileUserId = 10,
            managedVersionCode = 42,
        )

        store.save(final)

        assertEquals(final, ProfileJournalStore(file).load())
        assertFalse(File(temp.root, "profile-journal.json.tmp").exists())
        assertEquals(listOf("profile-journal.json"), temp.root.list().orEmpty().toList())
    }

    private fun journalFile(): File = File(temp.root, "profile-journal.json")
}
