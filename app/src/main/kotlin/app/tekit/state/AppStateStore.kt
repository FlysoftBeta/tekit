package app.tekit.state

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Owns one `app-state.json` file with pure `java.io.File` (no Android imports), so the App can point
 * it at `context.createDeviceProtectedStorageContext().getFilesDir()`.
 *
 * Reads and writes are serialized by one lock per store instance. [update] is the normal
 * read-modify-write entry point; [load] and [save] are exposed for the owner that keeps its own
 * snapshot.
 */
class AppStateStore(
    private val file: File,
    private val backupDir: File = File(file.parentFile, "backup"),
    private val onQuarantined: (backupName: String, storedVersion: Int?) -> Unit = { _, _ -> },
) {
    private val lock = Any()

    /**
     * Whether the record exists now.
     *
     * The owner calls this once before its first [load] to tell a fresh install from an existing
     * one; a missing file is a fresh install, not an empty state.
     */
    fun exists(): Boolean = synchronized(lock) { file.exists() }

    /**
     * Loads the stored state.
     *
     * Only two failures fall back to [AppState]: a missing file and a record this build cannot read.
     * The second case moves the original to `backupDir/app-state.json.corrupt-<epochMs>` first, so
     * defaults never overwrite data in place. A newer version is handled the same way: this App is
     * the only writer of the file, so a newer record means a downgrade and its shape must not be
     * guessed.
     *
     * A record older than [AppStateCodec.CURRENT_VERSION] is upgraded by the codec; its original is
     * preserved as `backupDir/app-state.json.v<old>` before the upgraded record is written.
     */
    fun load(): AppState = synchronized(lock) { loadLocked() }

    /**
     * Writes [state] atomically: a sibling temp file is written and fsynced, then renamed over the
     * record. A failed write removes the temp file.
     */
    fun save(state: AppState) {
        synchronized(lock) { saveLocked(state) }
    }

    /** Read-modify-write under the store lock; returns the state that was persisted. */
    fun update(block: (AppState) -> AppState): AppState =
        synchronized(lock) {
            val next = block(loadLocked())
            saveLocked(next)
            next
        }

    private fun loadLocked(): AppState {
        if (!file.exists()) {
            return AppState()
        }
        val contents =
            try {
                file.readBytes()
            } catch (e: IOException) {
                throw IllegalStateException("cannot read app state $file", e)
            }
        val text = contents.toString(Charsets.UTF_8)
        val oldVersion =
            try {
                AppStateCodec.versionOf(text)
            } catch (_: IllegalArgumentException) {
                return quarantine(storedVersion = null)
            }
        val state =
            try {
                AppStateCodec.decode(text)
            } catch (_: IllegalArgumentException) {
                return quarantine(storedVersion = oldVersion)
            }
        if (oldVersion < AppStateCodec.CURRENT_VERSION) {
            val backup = uniqueBackupFile("app-state.json.v$oldVersion")
            writeAtomically(backup, contents)
            saveLocked(state)
        }
        return state
    }

    private fun saveLocked(state: AppState) =
        writeAtomically(file, AppStateCodec.encode(state).toByteArray(Charsets.UTF_8))

    private fun writeAtomically(target: File, contents: ByteArray) {
        val directory =
            target.absoluteFile.parentFile
                ?: throw IllegalStateException("app state $target has no parent directory")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IllegalStateException("cannot create app state directory $directory")
        }
        val temp = File(directory, "${target.name}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(contents)
                out.fd.sync()
            }
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: IOException) {
            temp.delete()
            throw IllegalStateException("cannot write app state $target", e)
        }
    }

    private fun quarantine(storedVersion: Int?): AppState {
        val backup = uniqueBackupFile("app-state.json.corrupt-${System.currentTimeMillis()}")
        moveToBackup(backup)
        onQuarantined(backup.name, storedVersion)
        return AppState()
    }

    private fun moveToBackup(target: File) {
        if (!backupDir.isDirectory && !backupDir.mkdirs()) {
            throw IllegalStateException("cannot create app state backup directory $backupDir")
        }
        try {
            Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw IllegalStateException("cannot move app state $file to $target", e)
        }
    }

    private fun uniqueBackupFile(name: String): File {
        var candidate = File(backupDir, name)
        var index = 1
        while (candidate.exists()) {
            candidate = File(backupDir, "$name-$index")
            index += 1
        }
        return candidate
    }
}
