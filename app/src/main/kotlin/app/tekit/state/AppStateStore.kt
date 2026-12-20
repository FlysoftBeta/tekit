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
) {
    private val lock = Any()

    /**
     * Whether the record exists now.
     *
     * The owner calls this once before its first load for the installer appConfig gate; a missing
     * file is a fresh install, not an empty state.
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

    internal fun readSharedPreferences(): SharedPrimaryPreferences? = synchronized(lock) {
        try {
            AppStateCodec.decodeSharedPreferences(file.readText())
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Loads the record, or writes [initial] and returns it when no record exists.
     *
     * The owner starts with this so a fresh install record is persisted before any later write such
     * as the installer appConfig creates it. An existing record is loaded and returned unchanged; a
     * record that cannot be decoded fails in strict mode. The fallback mode quarantines it and
     * writes a default record so that the next start recognizes an existing installation.
     */
    fun loadOrSeed(initial: AppState, requireValid: Boolean = false): AppState =
        synchronized(lock) {
            if (!file.exists()) {
                saveLocked(initial)
                initial
            } else {
                val state = loadLocked(requireValid)
                if (!file.exists()) saveLocked(state)
                state
            }
        }

    /**
     * Writes [state] atomically: a sibling temp file is written and fsynced, then renamed over the
     * record. A failed write removes the temp file.
     */
    fun save(state: AppState) {
        synchronized(lock) { saveLocked(state) }
    }

    /** Read-modify-write under the store lock; returns the state that was persisted. */
    fun update(block: (AppState) -> AppState): AppState =
        update(requireValid = false, block = block)

    internal fun update(requireValid: Boolean, block: (AppState) -> AppState): AppState =
        synchronized(lock) {
            val next = block(loadLocked(requireValid))
            saveLocked(next)
            next
        }

    private fun loadLocked(requireValid: Boolean = false): AppState {
        if (!file.exists()) {
            check(!requireValid) { "missing app state $file" }
            return AppState()
        }
        val text =
            try {
                file.readText()
            } catch (e: IOException) {
                throw IllegalStateException("cannot read app state $file", e)
            }
        val oldVersion =
            try {
                AppStateCodec.versionOf(text)
            } catch (failure: IllegalArgumentException) {
                return unreadable(requireValid, failure)
            }
        val state =
            try {
                AppStateCodec.decode(text)
            } catch (failure: IllegalArgumentException) {
                return unreadable(requireValid, failure)
            }
        if (oldVersion < AppStateCodec.CURRENT_VERSION) {
            val target = File(backupDir, "app-state.json.v$oldVersion")
            prepareBackupDirectory()
            try {
                Files.copy(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                throw IllegalStateException("cannot back up app state $file to $target", e)
            }
            saveLocked(state)
        }
        return state
    }

    private fun unreadable(requireValid: Boolean, cause: IllegalArgumentException): AppState {
        if (requireValid) throw IllegalStateException("cannot decode app state $file", cause)
        return quarantine()
    }

    private fun saveLocked(state: AppState) {
        val text = AppStateCodec.encode(state)
        val directory =
            file.absoluteFile.parentFile
                ?: throw IllegalStateException("app state $file has no parent directory")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IllegalStateException("cannot create app state directory $directory")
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
        } catch (e: IOException) {
            temp.delete()
            throw IllegalStateException("cannot write app state $file", e)
        }
    }

    private fun quarantine(): AppState {
        moveToBackup(uniqueBackupFile("app-state.json.corrupt-${System.currentTimeMillis()}"))
        return AppState()
    }

    private fun moveToBackup(target: File) {
        prepareBackupDirectory()
        try {
            Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw IllegalStateException("cannot move app state $file to $target", e)
        }
    }

    private fun prepareBackupDirectory() {
        if (!backupDir.isDirectory && !backupDir.mkdirs()) {
            throw IllegalStateException("cannot create app state backup directory $backupDir")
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

    internal companion object {
        const val FILE_NAME = "app-state.json"
    }
}
