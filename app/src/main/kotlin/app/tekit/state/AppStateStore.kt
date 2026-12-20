package app.tekit.state

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption

/** Parser exceptions can contain the input JSON. Only this diagnostic leaves the store. */
internal class InvalidAppStateRecord : IllegalStateException(
    "无法解析 ${AppStateStore.FILE_NAME}，请检查文件格式和版本。原文件已保留。",
)

/** Serializes initialization, reads and updates of the Primary's `app-state.json`. */
class AppStateStore(
    private val file: File,
) {
    data class InitialRecord(val state: AppState, val created: Boolean)

    private val lock = Any()

    /** Loads the record or persists [initial] when missing, reporting whether this call created it. */
    fun loadOrSeed(initial: AppState): InitialRecord = synchronized(lock) {
        val saved = loadLocked()
        if (saved != null) {
            InitialRecord(saved, created = false)
        } else {
            saveLocked(initial)
            InitialRecord(initial, created = true)
        }
    }

    /** Updates an existing readable record and returns the new persisted state. */
    fun update(block: (AppState) -> AppState): AppState =
        synchronized(lock) {
            val current = checkNotNull(loadLocked()) { "missing app state $file" }
            val next = block(current)
            saveLocked(next)
            next
        }

    private fun loadLocked(): AppState? {
        val bytes =
            try {
                Files.readAllBytes(file.toPath())
            } catch (_: NoSuchFileException) {
                return null
            } catch (e: IOException) {
                throw IllegalStateException("cannot read app state $file", e)
            }
        val (sourceVersion, state) =
            try {
                AppStateCodec.decodeVersionedRecord(bytes)
            } catch (_: IllegalArgumentException) {
                throw InvalidAppStateRecord()
            }
        if (sourceVersion < AppStateCodec.CURRENT_VERSION) {
            val backupDir = File(file.parentFile, "backup")
            val target = File(backupDir, "$FILE_NAME.v$sourceVersion")
            if (!backupDir.isDirectory && !backupDir.mkdirs()) {
                throw IllegalStateException("cannot create app state backup directory $backupDir")
            }
            try {
                Files.copy(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                throw IllegalStateException("cannot back up app state $file to $target", e)
            }
            saveLocked(state)
        }
        return state
    }

    /** Writes and fsyncs a sibling temp file before atomically replacing the record. */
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

    internal companion object {
        const val FILE_NAME = "app-state.json"
    }
}
