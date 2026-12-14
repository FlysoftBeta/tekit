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
 * Owns the item directories in [root], `/sdcard/tekit/logs`: one directory per item with
 * `logcat.txt`, `dmesg.txt` and `meta.json`.
 *
 * The App is the only writer. Item ids are `<epochMs>-<seq>` and [list] sorts by start time. The
 * directory is shared storage, so an entry whose name is not an item id is never read or deleted.
 */
class LogStore(private val root: File) {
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
        return itemDirectories(root).mapNotNull(::readItem).sortedByDescending { it.startedAt }
    }

    fun delete(id: String) {
        val directory = directory(id)
        if (!directory.isDirectory) throw IOException("log item $id does not exist")
        remove(directory)
    }

    /** Deletes every item except [keep], which the collector uses for items with an open window. */
    fun clear(keep: Set<String> = emptySet()) {
        itemDirectories(root).forEach { directory ->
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
        var removed = 0
        for (directory in itemDirectories(root)) {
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
     * Moves the items of `<privateRoot>/items`, the App-private location, into this store. An
     * interrupted copy leaves its source in place and is overwritten by the next call.
     */
    fun importFrom(privateRoot: File) {
        for (source in itemDirectories(File(privateRoot, PRIVATE_ITEMS_DIRECTORY))) {
            val target = directory(source.name)
            source.copyRecursively(target, overwrite = true)
            // [closeAbandoned] reads the end of an unfinished window from this time.
            File(target, LOGCAT_FILE).setLastModified(File(source, LOGCAT_FILE).lastModified())
            remove(source)
        }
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

    fun file(id: String, kind: LogKind): File =
        if (kind == LogKind.LOGCAT) logcatFile(id) else dmesgFile(id)

    /**
     * The lines of one item file that match [filter], at most [maxLines]; a missing file reads as
     * empty. [triggerLine] is always included. It sits near the start of the file, so with it the
     * first half of the limit is taken from the start and the rest from the end; without it every
     * line comes from the end.
     */
    fun readLines(
        id: String,
        kind: LogKind,
        maxLines: Int,
        filter: LogFilter = LogFilter(),
        triggerLine: Int? = null,
    ): LogText {
        require(maxLines > 0) { "maxLines must be positive" }
        val file = file(id, kind)
        if (!file.isFile) return LogText(emptyList())
        val headLimit = if (triggerLine == null) 0 else maxLines / 2
        val head = mutableListOf<LogLine>()
        val tail = ArrayDeque<LogLine>()
        var omitted = 0
        file.bufferedReader().use { reader ->
            reader.lineSequence().forEachIndexed { number, text ->
                val line = LogLine(number, text, LogLevel.of(text))
                if (number != triggerLine && !filter.matches(line)) return@forEachIndexed
                if (head.size < headLimit) {
                    head += line
                    return@forEachIndexed
                }
                if (head.size + tail.size == maxLines) {
                    tail.removeFirst()
                    omitted++
                }
                tail.addLast(line)
            }
        }
        return LogText(head + tail, omitted, omittedAt = head.size)
    }

    /**
     * Whether every one of [terms] occurs in [label] or in a log file of the item, ignoring case.
     * [checkActive] runs regularly while the files are read and may throw to end the search.
     */
    fun contains(
        id: String,
        label: String,
        terms: List<String>,
        checkActive: () -> Unit = {},
    ): Boolean {
        val missing = terms.filterNotTo(mutableListOf()) { label.contains(it, ignoreCase = true) }
        for (kind in LogKind.entries) {
            if (missing.isEmpty()) return true
            val file = file(id, kind)
            if (!file.isFile) continue
            file.bufferedReader().use { reader ->
                reader.lineSequence().forEachIndexed { number, line ->
                    if (number % CHECK_INTERVAL_LINES == 0) checkActive()
                    missing.removeAll { line.contains(it, ignoreCase = true) }
                    if (missing.isEmpty()) return true
                }
            }
        }
        return missing.isEmpty()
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
        return File(root, id)
    }

    private fun itemDirectories(parent: File): List<File> =
        parent.listFiles { entry -> entry.isDirectory && ID_PATTERN.matches(entry.name) }
            .orEmpty()
            .toList()

    private fun remove(directory: File) {
        if (!directory.deleteRecursively() && directory.exists()) {
            throw IOException("could not delete ${directory.path}")
        }
    }

    companion object {
        const val LOGCAT_FILE = "logcat.txt"
        const val DMESG_FILE = "dmesg.txt"
        const val META_FILE = "meta.json"

        private const val PRIVATE_ITEMS_DIRECTORY = "items"
        private const val CHECK_INTERVAL_LINES = 1_000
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
