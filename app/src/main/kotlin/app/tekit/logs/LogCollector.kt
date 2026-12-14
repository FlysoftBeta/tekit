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
 * and saves an item on boot, on demand and when a keyword or preset matches. A windowed trigger
 * opens one item per reason/trigger burst: live lines are appended to it, and when its
 * post-trigger window ends the collector takes one dmesg snapshot and closes it. With a zero
 * window the item is immediate, so a matching line is rate-limited to one item per trigger every
 * few seconds to keep a crash loop from writing one item and one dmesg per line.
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
    private val triggerWindows = LogTriggerWindows()
    private val triggerRate = LogTriggerRate()
    private var generation = 0L
    private var captureJob: Job? = null
    private var sweepJob: Job? = null
    private var restartJob: Job? = null
    private var restartAttempts = 0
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
        ensureCapture(resetBackoff = true)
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
            ensureCapture(resetBackoff = true)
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

    private fun ensureCapture(resetBackoff: Boolean = false) {
        if (!DaemonRegistry.isConnected()) return
        synchronized(lock) {
            if (!wanted || captureJob?.isActive == true) return
            if (resetBackoff) restartAttempts = 0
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
            restartJob?.cancel()
            restartJob = null
            sweepJob?.cancel()
            sweepJob = null
            triggerWindows.clear()
            triggerRate.clear()
        }
        read?.let(::closeQuietly)
        job?.cancel()
        closeItems(openIds(), refreshDmesg = false)
    }

    /**
     * Runs the retention sweep on its own timer while a stream is open. One directory scan per
     * interval replaces one per finished item, which is what a noisy trigger would otherwise cause.
     */
    private fun startSweepTimer(captureGeneration: Long) {
        synchronized(lock) {
            if (generation != captureGeneration) return
            if (sweepJob?.isActive == true) return
            sweepJob = scope.launch(Dispatchers.IO) {
                while (currentCoroutineContext().isActive) {
                    delay(SWEEP_INTERVAL_MS)
                    if (!isCurrentGeneration(captureGeneration)) return@launch
                    sweep()
                }
            }
        }
    }

    private fun isCurrentGeneration(value: Long): Boolean =
        synchronized(lock) { generation == value }

    /**
     * Schedules one stream restart with exponential backoff while the daemon is still attached. A
     * daemon that detaches ends the stream; its attach edge restarts capture instead.
     */
    private fun scheduleRestart() {
        if (!DaemonRegistry.isConnected()) return
        val delayMs = synchronized(lock) {
            if (!wanted || restartJob?.isActive == true) return
            val shift = restartAttempts.coerceAtMost(MAX_BACKOFF_SHIFT)
            restartAttempts += 1
            RESTART_MIN_MS shl shift
        }
        restartJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)
            ensureCapture()
        }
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
            startSweepTimer(currentGeneration)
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
            var firstLine = true
            ParcelFileDescriptor.AutoCloseInputStream(read).bufferedReader().use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    if (firstLine) {
                        // A stream that delivers traffic is healthy; a later end starts at the minimum delay.
                        firstLine = false
                        synchronized(lock) { restartAttempts = 0 }
                    }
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
                        sweepJob?.cancel()
                        sweepJob = null
                        true
                    } else {
                        false
                    }
                }
            closeItemsOf(currentGeneration, refreshDmesg = false)
            if (current) {
                listener.onCollectorChanged()
                if (failure != null && wanted) {
                    if (DaemonRegistry.isConnected()) {
                        Log.w(TAG, "$failure; restarting the log stream")
                        scheduleRestart()
                    } else {
                        listener.onCollectorError(failure)
                    }
                }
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
     *
     * A windowed trigger is coalesced into its open item; a zero-window trigger has no open item to
     * join, so line triggers are rate-limited per key instead and the skipped lines never reach the
     * store.
     */
    private fun triggerLocked(
        reason: LogReason,
        trigger: String?,
        generation: Long,
    ): OpenItem? {
        val windowSeconds = config.postTriggerSeconds.coerceAtLeast(0)
        val key = LogTriggerKey(reason, trigger)
        val now = System.currentTimeMillis()
        if (windowSeconds == 0) {
            val lineTrigger = reason == LogReason.KEYWORD || reason == LogReason.PRESET
            if (lineTrigger && !triggerRate.allow(key, now)) return null
        } else if (triggerWindows.isOpen(key)) {
            // One item per reason/trigger burst: the live lines already extend the open item.
            return null
        }
        val startedAt = now
        val id = store.newId(startedAt)
        val output =
            try {
                store.createItem(id)
                store.openLogcatAppend(id).buffered()
            } catch (failure: IOException) {
                discard(id)
                throw failure
            }
        // The line that triggered is already the newest of the ring.
        val lookback = ring.snapshot()
        val item = LogItem(
            id = id,
            reason = reason,
            trigger = trigger,
            startedAt = startedAt,
            closedAt = null,
            keywords = config.keywords,
            preset = if (reason == LogReason.PRESET) trigger else null,
            triggerLine = (lookback.size - 1).coerceAtLeast(0),
        )
        try {
            lookback.forEach { line ->
                output.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
            output.flush()
            store.writeMeta(item)
        } catch (failure: IOException) {
            closeQuietly(output)
            discard(id)
            throw failure
        }
        val open = OpenItem(item, output, generation, windowSeconds)
        if (open.windowSeconds == 0) return open
        openItems[id] = open
        triggerWindows.register(key, id)
        open.timer = scope.launch {
            delay(open.windowSeconds * 1000L)
            closeItem(id, refreshDmesg = true)
        }
        return null
    }

    /** Ends one open item: close the logcat append, take dmesg, write `closedAt`. */
    private fun closeItem(
        id: String,
        refreshDmesg: Boolean,
    ) {
        val open = synchronized(lock) {
            triggerWindows.close(id)
            openItems.remove(id)
        } ?: return
        closeOpen(open, refreshDmesg)
        listener.onCollectorChanged()
    }

    private fun closeItems(
        ids: Set<String>,
        refreshDmesg: Boolean,
    ) {
        if (ids.isEmpty()) return
        val selected = synchronized(lock) {
            ids.mapNotNull { id ->
                triggerWindows.close(id)
                openItems.remove(id)
            }
        }
        closeItems(selected, refreshDmesg)
    }

    private fun closeItems(
        selected: List<OpenItem>,
        refreshDmesg: Boolean,
    ) {
        if (selected.isEmpty()) return
        selected.forEach { open -> closeOpen(open, refreshDmesg) }
        listener.onCollectorChanged()
    }

    private fun closeItemsOf(
        generation: Long,
        refreshDmesg: Boolean,
    ) {
        val selected = synchronized(lock) {
            val ids = openItems.values.filter { it.generation == generation }.map { it.item.id }.toSet()
            ids.mapNotNull { id ->
                triggerWindows.close(id)
                openItems.remove(id)
            }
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
        synchronized(lock) { triggerWindows.close(open.item.id) }
        closeQuietly(open.output)
        writeMeta(open.item.copy(closedAt = System.currentTimeMillis()))
        listener.onCollectorChanged()
    }

    private fun finishItem(open: OpenItem) {
        closeQuietly(open.output)
        captureDmesg()?.let { bytes -> writeDmesg(open.item.id, bytes) }
        writeMeta(open.item.copy(closedAt = System.currentTimeMillis()))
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

        /** How often retention runs while a stream is open; independent of the trigger rate. */
        const val SWEEP_INTERVAL_MS = 60_000L

        /** The first restart delay after the logcat stream ends; doubles up to the shift cap. */
        const val RESTART_MIN_MS = 1_000L
        const val MAX_BACKOFF_SHIFT = 5
    }
}
