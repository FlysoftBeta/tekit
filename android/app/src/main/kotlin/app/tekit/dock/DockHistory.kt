package app.tekit.dock

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ForegroundSwitch
import app.tekit.protocol.RecordFormat
import app.tekit.protocol.RpcException
import app.tekit.protocol.StoredRecord
import java.io.File
import java.io.IOException
import kotlin.math.pow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What the dock remembers about app use: one frecency record per package, the UsageStats cursor
 * and the pinned apps. Packages launched from the dock's app grid ([PackageUse.fromDrawer]) and
 * pinned packages are offered again once their tasks are gone ([offers]); the others are kept only
 * to rank their running tasks.
 */
@Serializable
internal data class DockHistory(
    val version: Int = VERSION,
    /** End of the last UsageStats window read; null before the first read. */
    val usageUntil: Long? = null,
    /** The package in the foreground at [usageUntil]. */
    val foreground: String? = null,
    val packages: List<PackageUse> = emptyList(),
    /** Packages of the pinned section of the app grid, in pin order. */
    val pinned: List<String> = DEFAULT_PINNED,
) {
    /**
     * Whether [use]'s app stays in the dock as a recent card after its tasks end. A pinned app
     * qualifies however it was opened, but only while it has a use record, so pins the user has not
     * opened lately do not crowd out the apps they have.
     */
    fun offers(use: PackageUse): Boolean = use.fromDrawer || use.packageName in pinned

    fun withPin(packageName: String, pin: Boolean): DockHistory =
        copy(pinned = if (pin) (pinned - packageName) + packageName else pinned - packageName)

    /** Gives the apps in [order] those places among the pins; pins left out keep theirs. */
    fun withPinnedOrder(order: List<String>): DockHistory {
        val wanted = order.distinct().filter { it in pinned }
        if (wanted.isEmpty()) return this
        val ranked = wanted.toSet()
        val next = wanted.iterator()
        return copy(pinned = pinned.map { if (it in ranked) next.next() else it })
    }

    companion object {
        const val VERSION = 2

        /** The console starts pinned: the grid is its only entry. */
        val DEFAULT_PINNED = listOf(Endpoints.APP_PACKAGE)

        /** `files/dock/history.json` in credential-encrypted storage; see `docs/upgrade.md`. */
        val FORMAT = RecordFormat(
            name = "dock/history.json",
            current = VERSION,
            serializer = serializer(),
            upgrades = mapOf(
                1 to { old ->
                    JsonObject(
                        old + mapOf(
                            "version" to JsonPrimitive(2),
                            "pinned" to JsonArray(DEFAULT_PINNED.map { JsonPrimitive(it) }),
                        ),
                    )
                },
            ),
        )
    }
}

@Serializable
internal data class PackageUse(
    val packageName: String,
    /** Frecency at [scoredAt]; it halves every [Frecency.HALF_LIFE_MS]. */
    val score: Double,
    val scoredAt: Long,
    val lastUsedAt: Long,
    val fromDrawer: Boolean,
)

/**
 * Exponentially decaying use counts: each use adds 1, and a score halves every three days. A
 * package unused for [FORGET_AFTER_MS] (when a single use has decayed below 0.05) is forgotten.
 */
internal object Frecency {
    const val HALF_LIFE_MS = 3L * 24 * 60 * 60 * 1000
    const val FORGET_AFTER_MS = 13L * 24 * 60 * 60 * 1000

    fun score(use: PackageUse, now: Long): Double = use.score * decay(now - use.scoredAt)

    /** Adds one use at [at]; a use older than the score's reference time is decayed to it. */
    fun used(use: PackageUse, at: Long): PackageUse = if (at >= use.scoredAt) {
        use.copy(score = score(use, at) + 1, scoredAt = at, lastUsedAt = maxOf(use.lastUsedAt, at))
    } else {
        use.copy(score = use.score + decay(use.scoredAt - at))
    }

    private fun decay(elapsed: Long): Double = 2.0.pow(-elapsed.toDouble() / HALF_LIFE_MS)

    /**
     * Folds one UsageStats window into the history. A switch counts as a use only when its package
     * roots a recent task ([taskRoots]): an activity another app pulled into its own task (a file
     * picker, a share target, a login page) is that app's use, not the picked package's.
     */
    fun ingest(
        history: DockHistory,
        until: Long,
        switches: List<ForegroundSwitch>,
        taskRoots: Set<String>,
    ): DockHistory {
        val uses = history.packages.associateBy { it.packageName }.toMutableMap()
        var foreground = history.foreground
        for (switch in switches) {
            if (switch.packageName == foreground) continue
            foreground = switch.packageName
            if (switch.packageName !in taskRoots) continue
            val use = uses[switch.packageName]
                ?: PackageUse(switch.packageName, 0.0, switch.at, switch.at, fromDrawer = false)
            uses[switch.packageName] = used(use, switch.at)
        }
        return history.copy(usageUntil = until, foreground = foreground, packages = uses.values.toList())
    }

    /** Marks [packageName] as launched from the app grid, so it stays offered after its tasks end. */
    fun launchedFromDrawer(history: DockHistory, packageName: String, now: Long): DockHistory {
        val existing = history.packages.firstOrNull { it.packageName == packageName }
        val marked = existing?.copy(fromDrawer = true, lastUsedAt = maxOf(existing.lastUsedAt, now))
            ?: PackageUse(packageName, 0.0, now, now, fromDrawer = true)
        return history.copy(packages = history.packages.filterNot { it.packageName == packageName } + marked)
    }

    fun forget(history: DockHistory, packageName: String): DockHistory =
        history.copy(packages = history.packages.filterNot { it.packageName == packageName })

    /**
     * Drops packages unused for [FORGET_AFTER_MS] and packages that are no longer installed; pins
     * only leave with their package.
     */
    fun prune(history: DockHistory, now: Long, installed: (String) -> Boolean): DockHistory =
        history.copy(
            packages = history.packages.filter { now - it.lastUsedAt <= FORGET_AFTER_MS && installed(it.packageName) },
            pinned = history.pinned.filter(installed),
        )
}

/**
 * Owns `files/dock/history.json` and the per-package card thumbnails beside it, all in
 * credential-encrypted storage: they record what the user did and show their screens, and the dock
 * reads them only after unlock. [DockController] owns the history in memory and saves each change.
 *
 * A file that cannot be decoded is moved to `files/dock/backup/history.json.corrupt-<time>` and
 * the dock starts from an empty history.
 */
internal class DockHistoryStore(context: Context) {
    private val directory = context.filesDir.resolve(DIRECTORY)
    private val file = directory.resolve(FILE)
    private val thumbnails = directory.resolve(THUMBNAIL_DIRECTORY)

    fun read(): DockHistory = synchronized(LOCK) { readLocked() }

    fun save(history: DockHistory) = synchronized(LOCK) {
        write(history)
        val kept = history.packages.filter(history::offers).map { thumbnailName(it.packageName) }.toSet()
        thumbnails.listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
    }

    /** Where the last screen of [packageName]'s most recent task is kept for its recent card. */
    fun thumbnail(packageName: String): File = thumbnails.resolve(thumbnailName(packageName))

    fun keepThumbnail(packageName: String, jpeg: ByteArray) = synchronized(LOCK) {
        writeAtomically(thumbnail(packageName), jpeg)
    }

    private fun readLocked(): DockHistory {
        if (!file.isFile) return DockHistory()
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw IllegalStateException("could not read $file", failure)
        }
        val stored = try {
            DockHistory.FORMAT.decode(text)
        } catch (failure: RpcException) {
            Log.e(TAG, "$FILE is unreadable; keeping a copy and starting empty", failure)
            val target = backupDirectory().resolve("$FILE.corrupt-${System.currentTimeMillis()}")
            if (!file.renameTo(target)) throw IllegalStateException("could not move $file to $target")
            return DockHistory()
        }
        return when (stored) {
            is StoredRecord.Current -> stored.value
            is StoredRecord.Upgraded -> {
                writeAtomically(backupDirectory().resolve("$FILE.v${stored.from}"), stored.original.toByteArray())
                write(stored.value)
                stored.value
            }
            is StoredRecord.Newer -> throw IllegalStateException(
                "$FILE has version ${stored.version}, newer than ${DockHistory.VERSION}",
            )
        }
    }

    private fun write(history: DockHistory) {
        writeAtomically(file, DockHistory.FORMAT.encode(history).toByteArray())
    }

    private fun backupDirectory(): File = directory.resolve(BACKUP_DIRECTORY).also { backup ->
        if (!backup.isDirectory && !backup.mkdirs()) throw IllegalStateException("could not create $backup")
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("could not create $parent")
        }
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (failure: IOException) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    private fun thumbnailName(packageName: String) = "$packageName.jpg"

    private companion object {
        const val TAG = "DockHistory"
        const val DIRECTORY = "dock"
        const val FILE = "history.json"
        const val BACKUP_DIRECTORY = "backup"
        const val THUMBNAIL_DIRECTORY = "thumbs"
        val LOCK = Any()
    }
}
