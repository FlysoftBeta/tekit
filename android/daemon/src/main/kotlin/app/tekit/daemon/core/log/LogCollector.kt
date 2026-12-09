package app.tekit.daemon.core.log

import android.os.SystemClock
import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LogCollectConfig
import app.tekit.protocol.LogItem
import app.tekit.protocol.LogKind
import app.tekit.protocol.LogTriggerReason
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * Captures logcat continuously and saves an item whenever a trigger fires: capture starting
 * (boot), a keyword or preset in a logcat line, or the App's request. An item is the lookback
 * (`logcat -d` and `dmesg` at the trigger) plus the live logcat lines appended for the post-trigger window; a
 * trigger inside an open window extends it instead of opening a second item.
 *
 * One coroutine owns all state (the capture, the open item, the config) and handles commands one at
 * a time, so the reader of the logcat process, the RPC handlers and the window timer never race.
 * The configuration lives in memory only; the App pushes it again to every daemon instance.
 */
internal class LogCollector(private val scope: CoroutineScope, private val store: LogStore) {
    private sealed interface Control {
        class Configure(val config: LogCollectConfig) : Control
        class TriggerNow(val done: CompletableDeferred<Unit>) : Control
        class Clear(val done: CompletableDeferred<Unit>) : Control
        class Pause(val done: CompletableDeferred<Unit>) : Control
        data object Resume : Control
        class WindowDue(val itemId: String) : Control
    }

    /** What the logcat reader delivers, in order. */
    private sealed interface Feed {
        class Line(val generation: Long, val text: String) : Feed
        class Ended(val generation: Long, val failure: String?) : Feed
    }

    private sealed interface State {
        /** Capture is not running; a configuration with `enabled` starts it. */
        data object Off : State

        /** Stopped for a handover or the exit: configurations are kept but start nothing. */
        data object Suspended : State

        class Running(val generation: Long, val process: Process, val reader: Job) : State {
            var open: OpenItem? = null

            /** The lines the last dump holds; they neither trigger nor get appended. */
            var covered: DumpOverlap? = null
        }
    }

    /** The item whose append window is open; its log file stays open for appending. */
    private class OpenItem(
        val id: String,
        val triggeredAt: Long,
        val window: ItemWindow,
        val output: OutputStream,
        var timer: Job?,
    )

    // Control has priority over the feed, so a command is not stuck behind a flood of lines.
    private val control = Channel<Control>(Channel.UNLIMITED)
    private val feed = Channel<Feed>(FEED_BUFFER)

    private var state: State = State.Off
    private var config = LogCollectConfig()
    private var matcher = KeywordMatcher(emptyList())
    private var generations = 0L

    init {
        scope.launch(Dispatchers.IO) {
            while (true) {
                val command = select<Any> {
                    control.onReceive { it }
                    feed.onReceive { it }
                }
                try {
                    when (command) {
                        is Control -> handle(command)
                        is Feed -> handle(command)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Throwable) {
                    // The owner must survive any one command so later triggers and pauses still work.
                    Log.w(TAG, "log collector: ${failure.describe()}")
                    (command as? Control)?.let(::failPending)
                }
            }
        }
    }

    /** Fails the caller awaiting a command the owner could not finish, so its await does not block forever. */
    private fun failPending(command: Control) {
        val error = RpcException(ErrorCode.INTERNAL, "the log collector could not handle the command")
        when (command) {
            is Control.TriggerNow -> command.done.completeExceptionally(error)
            is Control.Clear -> command.done.completeExceptionally(error)
            is Control.Pause -> command.done.completeExceptionally(error)
            else -> Unit
        }
    }

    /** Applies [config]: starts or stops capture and updates keywords, window and retention live. */
    fun configure(config: LogCollectConfig) {
        control.trySend(Control.Configure(config))
    }

    /** Saves an item now; [ErrorCode.UNAVAILABLE] while capture is not running. */
    suspend fun triggerNow() {
        val done = CompletableDeferred<Unit>()
        control.send(Control.TriggerNow(done))
        done.await()
    }

    /** Drops the open item, if any, and deletes every saved item; capture goes on. */
    suspend fun clear() {
        val done = CompletableDeferred<Unit>()
        control.send(Control.Clear(done))
        done.await()
    }

    /** Ends capture and closes the open item; the configuration is kept for [resume]. */
    suspend fun pause() {
        val done = CompletableDeferred<Unit>()
        control.send(Control.Pause(done))
        done.await()
    }

    /** Applies the kept configuration again after [pause]. */
    fun resume() {
        control.trySend(Control.Resume)
    }

    private fun handle(command: Control) {
        when (command) {
            is Control.Configure -> {
                config = command.config
                matcher = KeywordMatcher(config.keywords, config.presets)
                when (val current = state) {
                    State.Off -> if (config.enabled) startCapture()
                    State.Suspended -> Unit
                    is State.Running -> if (config.enabled) sweep(current.open?.id) else stopCapture(current)
                }
            }
            is Control.TriggerNow -> {
                val current = state
                if (current !is State.Running) {
                    command.done.completeExceptionally(RpcException(ErrorCode.UNAVAILABLE, "log capture is not running"))
                    return
                }
                try {
                    fire(current, LogTriggerReason.MANUAL.name, currentLine = null)
                    command.done.complete(Unit)
                } catch (failure: RpcException) {
                    command.done.completeExceptionally(failure)
                }
            }
            is Control.Clear -> {
                (state as? State.Running)?.let { running ->
                    running.open?.let { open ->
                        running.open = null
                        open.timer?.cancel()
                        try {
                            open.output.close()
                        } catch (failure: IOException) {
                            Log.w(TAG, "could not close the log of item ${open.id}: ${failure.describe()}")
                        }
                    }
                }
                try {
                    store.clear()
                    command.done.complete(Unit)
                } catch (failure: RpcException) {
                    command.done.completeExceptionally(failure)
                }
            }
            is Control.Pause -> {
                // Handover and exit must be quick, so the pause skips the closing dmesg refresh.
                (state as? State.Running)?.let { stopCapture(it, refreshDmesg = false) }
                state = State.Suspended
                command.done.complete(Unit)
            }
            Control.Resume -> {
                if (state == State.Suspended) {
                    state = State.Off
                    if (config.enabled) startCapture()
                }
            }
            is Control.WindowDue -> {
                val current = state as? State.Running ?: return
                val open = current.open?.takeIf { it.id == command.itemId } ?: return
                if (open.window.isDue(SystemClock.elapsedRealtime())) finalize(current, open) else armTimer(open)
            }
        }
    }

    private fun handle(item: Feed) {
        val current = state as? State.Running ?: return
        when (item) {
            is Feed.Ended -> {
                if (item.generation != current.generation) return
                Log.e(TAG, "logcat ended: ${item.failure ?: "end of stream"}")
                stopCapture(current)
            }
            is Feed.Line -> {
                if (item.generation != current.generation) return
                if (current.covered?.isNew(item.text) == false) return
                current.open?.let { append(current, it, item.text) }
                val reason = matcher.match(item.text) ?: return
                fire(current, reason, item.text)
            }
        }
    }

    private fun startCapture() {
        expandBuffer()
        sweep(keep = null)
        val process = try {
            LogCommands.startContinuous()
        } catch (failure: RpcException) {
            Log.e(TAG, "could not start log capture: ${failure.describe()}")
            return
        }
        val generation = ++generations
        val reader = scope.launch(Dispatchers.IO) { read(generation, process) }
        val running = State.Running(generation, process, reader)
        state = running
        if (config.bootTrigger) fire(running, LogTriggerReason.BOOT.name, currentLine = null)
    }

    /** Releases the capture: the single place the logcat process and its reader end. */
    private fun stopCapture(running: State.Running, refreshDmesg: Boolean = true) {
        running.open?.let { finalize(running, it, refreshDmesg) }
        running.reader.cancel()
        running.process.destroy()
        state = State.Off
    }

    private suspend fun read(generation: Long, process: Process) {
        val failure = try {
            process.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    // Suspends while the owner works, which holds logcat's pipe instead of growing a queue.
                    feed.send(Feed.Line(generation, line))
                }
            }
            null
        } catch (failure: IOException) {
            failure.describe()
        }
        feed.send(Feed.Ended(generation, failure))
    }

    private fun expandBuffer() {
        for (size in LogCommands.BUFFER_SIZES) {
            try {
                LogCommands.setBufferSize(size)
                Log.i(TAG, "log buffers set to $size")
                return
            } catch (failure: RpcException) {
                Log.w(TAG, "log buffers cannot be $size: ${failure.describe()}")
            }
        }
        Log.w(TAG, "log buffers keep the system size")
    }

    private fun sweep(keep: String?) {
        try {
            store.sweep(config.retentionDays, System.currentTimeMillis(), keep)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not sweep old log items: ${failure.describe()}")
        }
    }

    /** A failed trigger from the stream is logged and the capture goes on. */
    private fun fire(running: State.Running, reason: String, currentLine: String?) {
        try {
            trigger(running, reason, currentLine)
        } catch (failure: RpcException) {
            if (reason == LogTriggerReason.MANUAL.name) throw failure
            Log.e(TAG, "could not save a log item: ${failure.describe()}")
        }
    }

    private fun trigger(running: State.Running, reason: String, currentLine: String?) {
        val now = SystemClock.elapsedRealtime()
        val windowMs = config.postTriggerSeconds.coerceAtLeast(0) * 1000L
        val open = running.open
        if (open != null) {
            open.window.extend(reason, now, windowMs)
            open.output.flush()
            store.writeMeta(snapshot(open, closedAt = null))
            return
        }

        val triggeredAt = System.currentTimeMillis()
        val id = store.newId(triggeredAt)
        val logcat = store.createItem(id)
        try {
            LogCommands.dumpLogcat(logcat)
            LogCommands.dumpDmesg(store.file(id, LogKind.DMESG))
            running.covered = DumpOverlap(logcat.lastLine()?.takeUnless { it == currentLine })
            if (windowMs == 0L) {
                store.writeMeta(item(id, triggeredAt, listOf(reason), closedAt = System.currentTimeMillis()))
                Log.i(TAG, "saved log item $id")
                sweep(keep = null)
                return
            }
            val item = OpenItem(
                id = id,
                triggeredAt = triggeredAt,
                window = ItemWindow(reason, now, windowMs),
                output = FileOutputStream(logcat, true).buffered(),
                timer = null,
            )
            try {
                store.writeMeta(snapshot(item, closedAt = null))
            } catch (failure: RpcException) {
                item.output.close()
                throw failure
            }
            armTimer(item)
            running.open = item
            Log.i(TAG, "opened log item $id")
        } catch (failure: RpcException) {
            discard(id)
            throw failure
        } catch (failure: IOException) {
            discard(id)
            throw RpcException(ErrorCode.IO_ERROR, "could not save log item $id: ${failure.describe()}", failure)
        }
    }

    private fun append(running: State.Running, open: OpenItem, line: String) {
        try {
            open.output.write((line + "\n").toByteArray())
        } catch (failure: IOException) {
            Log.e(TAG, "could not append to log item ${open.id}: ${failure.describe()}")
            finalize(running, open)
        }
    }

    /**
     * Ends the window: closes the log file, takes the final dmesg (unless [refreshDmesg] is false, for
     * a fast handover or exit) and marks the item closed.
     */
    private fun finalize(running: State.Running, open: OpenItem, refreshDmesg: Boolean = true) {
        running.open = null
        open.timer?.cancel()
        try {
            open.output.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close the log of item ${open.id}: ${failure.describe()}")
        }
        if (refreshDmesg) {
            try {
                LogCommands.dumpDmesg(store.file(open.id, LogKind.DMESG))
            } catch (failure: RpcException) {
                Log.w(TAG, "could not refresh the dmesg of item ${open.id}: ${failure.describe()}")
            }
        }
        try {
            store.writeMeta(snapshot(open, closedAt = System.currentTimeMillis()))
            Log.i(TAG, "closed log item ${open.id}")
        } catch (failure: RpcException) {
            Log.e(TAG, "could not close log item ${open.id}: ${failure.describe()}")
        }
        sweep(keep = null)
    }

    private fun armTimer(open: OpenItem) {
        val remaining = (open.window.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        open.timer = scope.launch {
            delay(remaining)
            control.send(Control.WindowDue(open.id))
        }
    }

    private fun discard(id: String) {
        try {
            store.discard(id)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not remove the incomplete log item $id: ${failure.describe()}")
        }
    }

    private fun snapshot(open: OpenItem, closedAt: Long?): LogItem =
        item(open.id, open.triggeredAt, open.window.reasons, closedAt)

    private fun item(id: String, triggeredAt: Long, reasons: List<String>, closedAt: Long?) = LogItem(
        id = id,
        triggeredAt = triggeredAt,
        closedAt = closedAt,
        reasons = reasons,
        logcatBytes = store.file(id, LogKind.LOGCAT).length(),
        dmesgBytes = store.file(id, LogKind.DMESG).length(),
    )

    private fun File.lastLine(): String? =
        RandomAccessFile(this, "r").use { file ->
            val start = (file.length() - TAIL_BYTES).coerceAtLeast(0)
            val tail = ByteArray((file.length() - start).toInt())
            file.seek(start)
            file.readFully(tail)
            String(tail).trimEnd().substringAfterLast('\n').takeIf { it.isNotEmpty() }
        }

    private companion object {
        const val TAG = "teksystemd"
        const val FEED_BUFFER = 4096
        const val TAIL_BYTES = 16 * 1024L
    }
}
