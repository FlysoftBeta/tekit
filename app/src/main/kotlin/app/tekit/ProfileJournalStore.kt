package app.tekit

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Owns the `profile-journal.json` file with pure `java.io.File`, so the App can point it at
 * device-protected storage with `createDeviceProtectedStorageContext().getFilesDir()`.
 *
 * The file is independent of `app-state.json`, so the AppState schema and version stay unchanged.
 * [load] treats a missing, unreadable, malformed or unknown-version record as [ProfileJournal.none]
 * and never throws; [save] replaces the record with an fsynced sibling temp file and an atomic
 * rename.
 */
class ProfileJournalStore(private val file: File) {
    private val lock = Any()

    /** Whether the journal file exists now. */
    fun exists(): Boolean = synchronized(lock) { file.exists() }

    /**
     * Loads the journal, or [ProfileJournal.none] when it is missing or cannot be used.
     *
     * The fallback is deliberate: the journal is a recovery hint and must not prevent the process
     * from resolving a role or starting.
     */
    fun load(): ProfileJournal = synchronized(lock) { loadLocked() }

    /** Writes [journal] atomically. Blocking I/O. */
    fun save(journal: ProfileJournal) {
        synchronized(lock) { saveLocked(journal) }
    }

    /** Read-modify-write under the store lock; returns the journal that was persisted. */
    fun update(block: (ProfileJournal) -> ProfileJournal): ProfileJournal =
        synchronized(lock) {
            val next = block(loadLocked())
            saveLocked(next)
            next
        }

    private fun loadLocked(): ProfileJournal =
        try {
            if (file.exists()) {
                ProfileJournalCodec.decode(file.readText())
            } else {
                ProfileJournal.none()
            }
        } catch (failure: IOException) {
            ProfileJournal.none()
        } catch (failure: IllegalArgumentException) {
            ProfileJournal.none()
        } catch (failure: SecurityException) {
            ProfileJournal.none()
        }

    private fun saveLocked(journal: ProfileJournal) {
        val text = ProfileJournalCodec.encode(journal)
        val directory =
            file.absoluteFile.parentFile
                ?: throw IllegalStateException("profile journal $file has no parent directory")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IllegalStateException("cannot create profile journal directory $directory")
        }
        val temp = File(directory, "${file.name}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (failure: IOException) {
            temp.delete()
            throw IllegalStateException("cannot write profile journal $file", failure)
        }
    }
}
