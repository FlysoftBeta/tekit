package app.tekit.daemon.core.log

import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LogItem
import app.tekit.protocol.LogKind
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.SerializationException

/**
 * Owns `logs/items/`: one directory per item holding `logcat.txt`, `dmesg.txt` and `meta.json`.
 * teksystemd is the only writer. Item ids are `<epochMs>-<seq>` and sort by time.
 */
internal class LogStore(private val root: File = File(Endpoints.SDCARD_LOG_ITEMS_DIR)) {
    private val sequence = AtomicInteger()

    fun newId(now: Long): String = "$now-${sequence.incrementAndGet()}"

    /** Creates the item's directory and returns the file of [kind] in it. */
    fun createItem(id: String): File {
        val directory = directory(id)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw RpcException(ErrorCode.IO_ERROR, "could not create ${directory.path}")
        }
        return file(id, LogKind.LOGCAT)
    }

    fun file(id: String, kind: LogKind): File =
        File(directory(id), if (kind == LogKind.LOGCAT) LOGCAT_FILE else DMESG_FILE)

    /** Writes [item] as the item's `meta.json`; a reader sees the old or the new one, never a torn file. */
    fun writeMeta(item: LogItem) {
        val directory = directory(item.id)
        val temporary = File(directory, "$META_FILE.tmp")
        try {
            temporary.writeText(WireJson.json.encodeToString(LogItem.serializer(), item))
            Files.move(
                temporary.toPath(),
                File(directory, META_FILE).toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (failure: IOException) {
            temporary.delete()
            throw RpcException(ErrorCode.IO_ERROR, "could not write the meta of log item ${item.id}: ${failure.describe()}", failure)
        }
    }

    /**
     * The items, newest first. The sizes are those of the files now, so an item whose append window
     * is open reports what has been written so far. An item without a readable meta is skipped.
     */
    fun list(): List<LogItem> {
        val directories = root.listFiles { entry -> entry.isDirectory } ?: return emptyList()
        return directories.mapNotNull(::readItem).sortedByDescending { it.triggeredAt }
    }

    fun delete(id: String) {
        val directory = directory(id)
        if (!directory.isDirectory) throw RpcException(ErrorCode.NOT_FOUND, "log item $id does not exist")
        removeDirectory(directory)
    }

    /** Deletes every item. */
    fun clear() {
        val directories = root.listFiles { entry -> entry.isDirectory } ?: return
        directories.forEach(::removeDirectory)
    }

    /** Opens the item's file read-only; the caller closes it. */
    fun openFile(id: String, kind: LogKind): ParcelFileDescriptor {
        val file = file(id, kind)
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (failure: FileNotFoundException) {
            throw RpcException(ErrorCode.NOT_FOUND, "log item $id has no ${kind.name.lowercase()} file", failure)
        }
    }

    /** Removes an item that was never completed. */
    fun discard(id: String) {
        removeDirectory(directory(id))
    }

    /** Deletes every item older than [retentionDays] except [keep]; returns how many went. */
    fun sweep(retentionDays: Int, now: Long, keep: String?): Int {
        val cutoff = retentionCutoff(now, retentionDays)
        val directories = root.listFiles { entry -> entry.isDirectory } ?: return 0
        var removed = 0
        for (directory in directories) {
            if (directory.name == keep) continue
            val triggeredAt = idTime(directory.name) ?: continue
            if (triggeredAt < cutoff) {
                removeDirectory(directory)
                removed++
            }
        }
        return removed
    }

    /**
     * Closes the items a previous daemon instance left with an open window, at the time their log
     * was last written. Called before any collector exists, so no item is open on purpose.
     */
    fun closeAbandoned() {
        for (item in list()) {
            if (item.closedAt != null) continue
            val closedAt = file(item.id, LogKind.LOGCAT).lastModified().takeIf { it > 0 } ?: item.triggeredAt
            try {
                writeMeta(item.copy(closedAt = closedAt))
            } catch (failure: RpcException) {
                Log.w(TAG, "could not close the abandoned log item ${item.id}: ${failure.describe()}")
            }
        }
    }

    private fun readItem(directory: File): LogItem? {
        val meta = File(directory, META_FILE)
        return try {
            val item = WireJson.json.decodeFromString(LogItem.serializer(), meta.readText())
            if (item.id != directory.name) throw SerializationException("id ${item.id} does not match the directory")
            item.copy(
                logcatBytes = File(directory, LOGCAT_FILE).length(),
                dmesgBytes = File(directory, DMESG_FILE).length(),
            )
        } catch (failure: IOException) {
            Log.w(TAG, "skipping log item ${directory.name}: ${failure.describe()}")
            null
        } catch (failure: SerializationException) {
            Log.w(TAG, "skipping log item ${directory.name}: ${failure.describe()}")
            null
        }
    }

    /** The id comes from the App; only the shape the store generates names a directory. */
    private fun directory(id: String): File {
        if (!ID_PATTERN.matches(id)) throw RpcException(ErrorCode.BAD_REQUEST, "invalid log item id")
        return File(root, id)
    }

    private fun removeDirectory(directory: File) {
        if (!directory.deleteRecursively() && directory.exists()) {
            throw RpcException(ErrorCode.IO_ERROR, "could not delete ${directory.path}")
        }
    }

    companion object {
        private const val TAG = "teksystemd"
        const val LOGCAT_FILE = "logcat.txt"
        const val DMESG_FILE = "dmesg.txt"
        const val META_FILE = "meta.json"
        private val ID_PATTERN = Regex("""\d{1,18}-\d{1,9}""")

        /** The trigger time an item id encodes. */
        fun idTime(id: String): Long? = if (ID_PATTERN.matches(id)) id.substringBefore('-').toLongOrNull() else null

        /** Items triggered before this instant are expired; at least one day is always kept. */
        fun retentionCutoff(now: Long, retentionDays: Int): Long =
            now - TimeUnit.DAYS.toMillis(retentionDays.coerceAtLeast(1).toLong())
    }
}
