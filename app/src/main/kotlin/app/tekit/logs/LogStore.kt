package app.tekit.logs

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The last lines of an item file and whether the file held more. */
data class LogText(
    val lines: List<String>,
    val truncated: Boolean,
)

/**
 * Versioned strict codec for `meta.json`.
 *
 * The envelope carries the version and the item; malformed JSON, a missing field, an unknown field
 * and a version other than [CURRENT_VERSION] are all errors, never silently patched.
 */
object LogMetaCodec {
    const val CURRENT_VERSION: Int = 1

    private val json: Json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    @Serializable
    private data class Meta(
        val version: Int,
        val item: LogItem,
    )

    fun encode(item: LogItem): String = json.encodeToString(Meta.serializer(), Meta(CURRENT_VERSION, item))

    /** @throws IllegalArgumentException when the record is not a valid version-1 meta. */
    fun decode(text: String): LogItem {
        val meta =
            try {
                json.decodeFromString(Meta.serializer(), text)
            } catch (failure: SerializationException) {
                throw IllegalArgumentException("invalid log meta: ${failure.message}", failure)
            }
        if (meta.version != CURRENT_VERSION) {
            throw IllegalArgumentException(
                "log meta version ${meta.version} is not the supported $CURRENT_VERSION",
            )
        }
        return meta.item
    }
}

/**
 * Owns `logs/items/` in credential-encrypted App storage: one directory per item with
 * `logcat.txt`, `dmesg.txt` and `meta.json`.
 *
 * The App is the only writer. Item ids are `<epochMs>-<seq>` and [list] sorts by start time. The
 * store takes a plain [File] so it stays independent of the Android context; the caller supplies
 * `files/logs`.
 */
class LogStore(private val root: File) {
    private val itemsDirectory = File(root, ITEMS_DIRECTORY)
    private val sequence = AtomicInteger()

    fun newId(now: Long): String = "$now-${sequence.incrementAndGet()}"

    /** Creates the item's directory on demand; returns nothing, callers use [logcatFile]. */
    fun createItem(id: String) {
        val directory = directory(id)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("could not create ${directory.path}")
        }
    }

    fun logcatFile(id: String): File = File(directory(id), LOGCAT_FILE)

    fun dmesgFile(id: String): File = File(directory(id), DMESG_FILE)

    /** Appends one chunk of logcat bytes; the live appender of a window uses [openLogcatAppend]. */
    fun appendLogcat(id: String, bytes: ByteArray) {
        FileOutputStream(logcatFile(id), true).use { it.write(bytes) }
    }

    /** Opens the logcat file for appending; the caller closes it when the window ends. */
    fun openLogcatAppend(id: String): FileOutputStream = FileOutputStream(logcatFile(id), true)

    /** Replaces `dmesg.txt` with one snapshot. */
    fun writeDmesg(id: String, bytes: ByteArray) {
        FileOutputStream(dmesgFile(id)).use { it.write(bytes) }
    }

    /** Writes `meta.json` atomically: a reader sees the old or the new record, never a torn one. */
    fun writeMeta(item: LogItem) {
        val directory = directory(item.id)
        val temporary = File(directory, "$META_FILE.tmp")
        try {
            temporary.writeText(LogMetaCodec.encode(item))
            Files.move(
                temporary.toPath(),
                File(directory, META_FILE).toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (failure: IOException) {
            temporary.delete()
            throw failure
        }
    }

    /** Every readable item, newest first; an item without a readable meta is skipped. */
    fun list(): List<LogItem> {
        val directories = itemsDirectory.listFiles { entry -> entry.isDirectory } ?: return emptyList()
        return directories.mapNotNull(::readItem).sortedByDescending { it.startedAt }
    }

    fun delete(id: String) {
        val directory = directory(id)
        if (!directory.isDirectory) throw IOException("log item $id does not exist")
        remove(directory)
    }

    /** Deletes every item except [keep], which the collector uses for items with an open window. */
    fun clear(keep: Set<String> = emptySet()) {
        val directories = itemsDirectory.listFiles { entry -> entry.isDirectory } ?: return
        directories.forEach { directory ->
            if (directory.name !in keep) remove(directory)
        }
    }

    /** Deletes every item started before [retentionCutoff] except [keep]; returns how many went. */
    fun sweep(
        retentionDays: Int,
        now: Long,
        keep: Set<String> = emptySet(),
    ): Int {
        val cutoff = retentionCutoff(retentionDays, now)
        val directories = itemsDirectory.listFiles { entry -> entry.isDirectory } ?: return 0
        var removed = 0
        for (directory in directories) {
            if (directory.name in keep) continue
            val startedAt = idTime(directory.name) ?: continue
            if (startedAt < cutoff) {
                remove(directory)
                removed++
            }
        }
        return removed
    }

    /**
     * Closes items a previous App process left with an open window, at the time their logcat file
     * was last written. The collector calls this before it opens its own stream.
     */
    fun closeAbandoned() {
        for (item in list()) {
            if (item.closedAt != null) continue
            val closedAt = logcatFile(item.id).lastModified().takeIf { it > 0 } ?: item.startedAt
            writeMeta(item.copy(closedAt = closedAt))
        }
    }

    /** The last [maxLines] lines of one item file; a missing file reads as empty. */
    fun readLines(
        id: String,
        kind: LogKind,
        maxLines: Int,
    ): LogText {
        require(maxLines > 0) { "maxLines must be positive" }
        val file = if (kind == LogKind.LOGCAT) logcatFile(id) else dmesgFile(id)
        if (!file.isFile) return LogText(emptyList(), truncated = false)
        val tail = ArrayDeque<String>()
        var truncated = false
        file.bufferedReader().use { reader ->
            for (line in reader.lineSequence()) {
                if (tail.size == maxLines) {
                    tail.removeFirst()
                    truncated = true
                }
                tail.addLast(line)
            }
        }
        return LogText(tail.toList(), truncated)
    }

    private fun readItem(directory: File): LogItem? {
        val meta = File(directory, META_FILE)
        return try {
            val item = LogMetaCodec.decode(meta.readText())
            if (item.id != directory.name) return null
            item
        } catch (failure: IOException) {
            null
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    /** Only a generated id may name a directory; the id comes from this store. */
    private fun directory(id: String): File {
        require(ID_PATTERN.matches(id)) { "invalid log item id" }
        return File(itemsDirectory, id)
    }

    private fun remove(directory: File) {
        if (!directory.deleteRecursively() && directory.exists()) {
            throw IOException("could not delete ${directory.path}")
        }
    }

    companion object {
        const val LOGCAT_FILE = "logcat.txt"
        const val DMESG_FILE = "dmesg.txt"
        const val META_FILE = "meta.json"

        private const val ITEMS_DIRECTORY = "items"
        private val ID_PATTERN = Regex("""\d{1,18}-\d{1,9}""")

        /** The start time an item id encodes. */
        fun idTime(id: String): Long? =
            if (ID_PATTERN.matches(id)) id.substringBefore('-').toLongOrNull() else null

        /** Items started before this instant are expired; at least one day is always kept. */
        fun retentionCutoff(
            retentionDays: Int,
            now: Long = System.currentTimeMillis(),
        ): Long = now - TimeUnit.DAYS.toMillis(retentionDays.coerceAtLeast(1).toLong())
    }
}
