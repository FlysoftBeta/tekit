package app.tekit.logs

import android.os.ParcelFileDescriptor
import android.util.Log
import app.tekit.DaemonClient
import app.tekit.DaemonRegistry
import app.tekit.protocol.describe
import app.tekit.state.LogCollectConfig
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The App-side owner of continuous log capture.
 *
 * While enabled it holds one logcat pipe from tekit-daemon, keeps a bounded lookback of the lines
 * and saves an item on boot, on demand and when a keyword or preset matches. Each trigger opens
 * its own item with the lookback; live lines are appended to every open item, and when an item's
 * post-trigger window ends the collector takes one dmesg snapshot and closes the item.
 *
 * The App owns every file and the whole state; the daemon only writes into pipes. If this process
 * dies the descriptors close, the daemon's stream ends and the next App start reopens the stream
 * when the configuration is still enabled. [start] is idempotent: a running stream keeps going and
 * only its configuration is replaced.
 */
internal class LogCollector(
    private val store: LogStore,
    private val daemon: DaemonClient,
    private val scope: CoroutineScope,
    private val listener: Listener,
) {
    interface Listener {
        /** The item list or the collecting flag changed; the owner should refresh its snapshot. */
        fun onCollectorChanged()

        /** A capture failure that must be shown to the user; capture itself keeps running. */
        fun onCollectorError(message: String)
    }

    private class OpenItem(
        val item: LogItem,
        val output: OutputStream,
        val generation: Long,
        val windowSeconds: Int,
    ) {
        var timer: Job? = null
    }

    private val lock = Any()
    private val ring = LogRing()
    private val openItems = LinkedHashMap<String, OpenItem>()
    private var generation = 0L
    private var captureJob: Job? = null
    private var readEnd: ParcelFileDescriptor? = null

    @Volatile
    private var config = LogCollectConfig()

    @Volatile
    private var wanted = false

    private var matcher = KeywordMatcher(emptyList(), emptyList())

    /** Whether a logcat stream is currently held; the UI uses it to show the capture state. */
    val isCollecting: Boolean
        get() = synchronized(lock) { captureJob?.isActive == true }

    /** Ids whose append window is open; retention and "clear" must keep them. */
    fun openIds(): Set<String> = synchronized(lock) { openItems.keys.toSet() }

    /**
     * Applies [newConfig]. A running capture only replaces its matcher and window settings; it is
     * restarted when it is not running, and stopped when collection is disabled.
     */
    fun start(newConfig: LogCollectConfig) {
        synchronized(lock) {
            config = newConfig
            matcher = KeywordMatcher(newConfig.keywords, newConfig.presets)
            wanted = newConfig.enabled
        }
        if (!newConfig.enabled) {
            stop()
            return
        }
        ensureCapture()
    }

    /** Ends capture and closes open items without taking a final dmesg, so teardown stays quick. */
    fun stop() {
        synchronized(lock) { wanted = false }
        cancelCapture()
        listener.onCollectorChanged()
    }

    /**
     * Called when the daemon attaches or dies. A new daemon starts a stream that the previous one
     * cannot provide; a dead daemon ends the pipe and the open items.
     */
    fun onDaemonChanged(connected: Boolean) {
        if (connected) {
            ensureCapture()
        } else {
            cancelCapture()
            listener.onCollectorChanged()
        }
    }

    /** Saves an item now with the current lookback. Throws when capture is not running. */
    suspend fun captureNow() =
        withContext(Dispatchers.IO) {
            var immediate: OpenItem? = null
            synchronized(lock) {
                if (!wanted || captureJob?.isActive != true) {
                    throw IllegalStateException("日志收集未运行")
                }
                immediate = triggerLocked(LogReason.MANUAL, null, generation)
            }
            listener.onCollectorChanged()
            immediate?.let(::finishItem)
        }

    private fun ensureCapture() {
        if (!DaemonRegistry.isConnected()) return
        synchronized(lock) {
            if (!wanted || captureJob?.isActive == true) return
            captureJob = scope.launch(Dispatchers.IO) { runCapture() }
        }
    }

    /** Invalidates the current capture generation, closes its items and unblocks its reader. */
    private fun cancelCapture() {
        val job: Job?
        val read: ParcelFileDescriptor?
        synchronized(lock) {
            generation += 1
            job = captureJob
            read = readEnd
            readEnd = null
            ring.clear()
        }
        read?.let(::closeQuietly)
        job?.cancel()
        closeItems(openIds(), refreshDmesg = false)
    }

    private suspend fun runCapture() {
        if (!currentCoroutineContext().isActive) return
        val currentGeneration: Long
        val bootTrigger: Boolean
        synchronized(lock) {
            generation += 1
            currentGeneration = generation
            bootTrigger = config.bootTrigger
        }
        var failure: String? = null
        try {
            try {
                store.closeAbandoned()
            } catch (error: IOException) {
                Log.w(TAG, "could not close an abandoned log item: ${error.describe()}")
            }
            sweep()
            listener.onCollectorChanged()
            val pipe = ParcelFileDescriptor.createPipe()
            val read = pipe[0]
            val stale =
                synchronized(lock) {
                    if (generation != currentGeneration) {
                        true
                    } else {
                        readEnd = read
                        false
                    }
                }
            if (stale) {
                closeQuietly(read)
                closeQuietly(pipe[1])
                return
            }
            try {
                daemon.startLogcatStream(pipe[1])
            } catch (failure: Exception) {
                closeQuietly(read)
                throw failure
            }
            listener.onCollectorChanged()
            if (bootTrigger) fireBoot(currentGeneration)
            ParcelFileDescriptor.AutoCloseInputStream(read).bufferedReader().use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    ingest(line, currentGeneration)
                }
            }
            if (currentCoroutineContext().isActive) failure = "日志流已结束"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = "日志采集失败：${error.describe()}"
        } finally {
            val current =
                synchronized(lock) {
                    if (generation == currentGeneration) {
                        captureJob = null
                        readEnd = null
                        ring.clear()
                        true
                    } else {
                        false
                    }
                }
            closeItemsOf(currentGeneration, refreshDmesg = false)
            if (current) {
                listener.onCollectorChanged()
                if (failure != null && wanted) listener.onCollectorError(failure)
            }
        }
    }

    /** Fires the boot trigger without letting a failed write end the stream. */
    private fun fireBoot(generation: Long) {
        var immediate: OpenItem? = null
        var message: String? = null
        synchronized(lock) {
            if (generation != this.generation) return
            try {
                immediate = triggerLocked(LogReason.BOOT, null, generation)
            } catch (failure: IOException) {
                message = "保存开机日志条目失败：${failure.describe()}"
            }
        }
        if (immediate != null) listener.onCollectorChanged()
        message?.let(listener::onCollectorError)
        immediate?.let(::finishItem)
    }

    /** One logcat line: extend every open item, then open at most one new item for it. */
    private fun ingest(line: String, generation: Long) {
        var immediate: OpenItem? = null
        var created = false
        var triggerError: String? = null
        val broken: List<OpenItem>
        synchronized(lock) {
            if (generation != this.generation) return
            ring.add(line)
            val unusable = mutableListOf<OpenItem>()
            val iterator = openItems.values.iterator()
            while (iterator.hasNext()) {
                val open = iterator.next()
                if (open.generation != generation) continue
                try {
                    open.output.write((line + "\n").toByteArray(Charsets.UTF_8))
                } catch (failure: IOException) {
                    iterator.remove()
                    unusable += open
                }
            }
            broken = unusable
            val match = matcher.match(line)
            if (match != null) {
                try {
                    immediate = triggerLocked(match.reason, match.trigger, generation)
                    created = true
                } catch (failure: IOException) {
                    triggerError = "保存日志条目失败：${failure.describe()}"
                }
            }
        }
        broken.forEach(::closeBroken)
        if (created) listener.onCollectorChanged()
        triggerError?.let(listener::onCollectorError)
        immediate?.let(::finishItem)
    }

    /**
     * Creates the item of one trigger and seeds it with the ring buffer. Returns the item when its
     * window is zero (the caller closes it at once); a windowed item is registered and returns null.
     */
    private fun triggerLocked(
        reason: LogReason,
        trigger: String?,
        generation: Long,
    ): OpenItem? {
        val startedAt = System.currentTimeMillis()
        val id = store.newId(startedAt)
        val output =
            try {
                store.createItem(id)
                store.openLogcatAppend(id).buffered()
            } catch (failure: IOException) {
                discard(id)
                throw failure
            }
        val item = LogItem(
            id = id,
            reason = reason,
            trigger = trigger,
            startedAt = startedAt,
            closedAt = null,
            keywords = config.keywords,
            preset = if (reason == LogReason.PRESET) trigger else null,
        )
        try {
            ring.snapshot().forEach { line ->
                output.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
            output.flush()
            store.writeMeta(item)
        } catch (failure: IOException) {
            closeQuietly(output)
            discard(id)
            throw failure
        }
        val open = OpenItem(item, output, generation, config.postTriggerSeconds.coerceAtLeast(0))
        if (open.windowSeconds == 0) return open
        openItems[id] = open
        open.timer = scope.launch {
            delay(open.windowSeconds * 1000L)
            closeItem(id, refreshDmesg = true)
        }
        return null
    }

    /** Ends one open item: close the logcat append, take dmesg, write `closedAt`, sweep. */
    private fun closeItem(
        id: String,
        refreshDmesg: Boolean,
    ) {
        val open = synchronized(lock) { openItems.remove(id) } ?: return
        closeOpen(open, refreshDmesg)
        sweep()
        listener.onCollectorChanged()
    }

    private fun closeItems(
        ids: Set<String>,
        refreshDmesg: Boolean,
    ) {
        if (ids.isEmpty()) return
        val selected = synchronized(lock) {
            ids.mapNotNull { openItems.remove(it) }
        }
        closeItems(selected, refreshDmesg)
    }

    private fun closeItems(
        selected: List<OpenItem>,
        refreshDmesg: Boolean,
    ) {
        if (selected.isEmpty()) return
        selected.forEach { open -> closeOpen(open, refreshDmesg) }
        sweep()
        listener.onCollectorChanged()
    }

    private fun closeItemsOf(
        generation: Long,
        refreshDmesg: Boolean,
    ) {
        val selected = synchronized(lock) {
            val ids = openItems.values.filter { it.generation == generation }.map { it.item.id }.toSet()
            ids.mapNotNull { openItems.remove(it) }
        }
        closeItems(selected, refreshDmesg)
    }

    private fun closeOpen(
        open: OpenItem,
        refreshDmesg: Boolean,
    ) {
        open.timer?.cancel()
        closeQuietly(open.output)
        if (refreshDmesg) {
            captureDmesg()?.let { bytes -> writeDmesg(open.item.id, bytes) }
        }
        writeMeta(open.item.copy(closedAt = System.currentTimeMillis()))
    }

    /** Keeps an item usable when its append failed; its window cannot continue. */
    private fun closeBroken(open: OpenItem) {
        open.timer?.cancel()
        closeQuietly(open.output)
        writeMeta(open.item.copy(closedAt = System.currentTimeMillis()))
        listener.onCollectorChanged()
    }

    private fun finishItem(open: OpenItem) {
        closeQuietly(open.output)
        captureDmesg()?.let { bytes -> writeDmesg(open.item.id, bytes) }
        writeMeta(open.item.copy(closedAt = System.currentTimeMillis()))
        sweep()
        listener.onCollectorChanged()
    }

    /** Reads one dmesg snapshot through a second pipe; a failure keeps the item without dmesg. */
    private fun captureDmesg(): ByteArray? {
        val pipe =
            try {
                ParcelFileDescriptor.createPipe()
            } catch (failure: IOException) {
                Log.w(TAG, "could not create the dmesg pipe: ${failure.describe()}")
                return null
            }
        val read = pipe[0]
        try {
            daemon.startDmesgStream(pipe[1])
        } catch (failure: Exception) {
            closeQuietly(read)
            Log.w(TAG, "could not start the dmesg stream: ${failure.describe()}")
            return null
        }
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(read).use { it.readBytes() }
        } catch (failure: IOException) {
            Log.w(TAG, "could not read the dmesg stream: ${failure.describe()}")
            null
        }
    }

    private fun sweep() {
        try {
            store.sweep(config.retentionDays, System.currentTimeMillis(), openIds())
        } catch (failure: IOException) {
            Log.w(TAG, "could not sweep old log items: ${failure.describe()}")
        }
    }

    private fun writeDmesg(
        id: String,
        bytes: ByteArray,
    ) {
        try {
            store.writeDmesg(id, bytes)
        } catch (failure: IOException) {
            listener.onCollectorError("写入 dmesg 失败：${failure.describe()}")
        }
    }

    private fun writeMeta(item: LogItem) {
        try {
            store.writeMeta(item)
        } catch (failure: IOException) {
            listener.onCollectorError("写入日志条目失败：${failure.describe()}")
        }
    }

    private fun discard(id: String) {
        try {
            store.delete(id)
        } catch (failure: IOException) {
            Log.w(TAG, "could not remove the incomplete log item $id: ${failure.describe()}")
        }
    }

    private fun closeQuietly(output: OutputStream) {
        try {
            output.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close a log item: ${failure.describe()}")
        }
    }

    private fun closeQuietly(file: ParcelFileDescriptor) {
        try {
            file.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close a log pipe: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "LogCollector"
    }
}
