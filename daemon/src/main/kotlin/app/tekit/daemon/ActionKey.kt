package app.tekit.daemon

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.system.AssistantSettings
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.RpcException
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Runs one input source and owns the InputReader property when using the logcat fallback. */
internal class ActionKey(private val runtime: DaemonRuntime) {
    private val guard = Any()
    private val dispatcher = ActionKeyDispatcher()
    private val handler = Handler(Looper.getMainLooper())
    private val dispatching = AtomicBoolean()
    private val finishSequence = Runnable {
        synchronized(guard) {
            if (!closed) dispatcher.onTimeout(SystemClock.uptimeMillis())?.let(::dispatch)
        }
    }

    @Volatile
    private var closed = false
    private var previousLevel: String? = null
    private var logcat: Process? = null

    fun start() {
        thread(name = "tekit-action-key", isDaemon = true) {
            try {
                ActionKeyInput().listen(
                    isClosed = { closed },
                    onStarted = { Log.i(TAG, "listening for Action Key via evdev: ${it.joinToString()}") },
                    onKey = { event ->
                        synchronized(guard) {
                            if (!closed) {
                                if (System.currentTimeMillis() - event.timeMs !in 0..MAX_EVENT_DELAY_MS) {
                                    throw IOException("evdev timestamp is outside the live event window")
                                }
                                acceptEvent(event)
                            }
                        }
                    },
                    onStopped = { synchronized(guard) { resetGesture() } },
                )
            } catch (failure: Exception) {
                if (!closed) Log.w(TAG, "Action Key evdev unavailable; falling back to InputReader logcat", failure)
            }
            while (!closed) {
                try {
                    enableVerboseLogging()
                    listenLogcat()
                    if (!closed) Log.w(TAG, "InputReader logcat ended")
                } catch (failure: Exception) {
                    if (!closed) Log.w(TAG, "InputReader listener failed", failure)
                }
                if (!closed) SystemClock.sleep(RETRY_MS)
            }
        }
    }

    fun close() {
        synchronized(guard) {
            closed = true
            resetGesture()
            logcat?.destroy()
            val oldLevel = previousLevel ?: return
            try {
                if (command("getprop", PROPERTY) == VERBOSE) command("setprop", PROPERTY, oldLevel)
            } catch (failure: Exception) {
                Log.w(TAG, "could not restore $PROPERTY", failure)
            }
        }
    }

    private fun enableVerboseLogging() {
        synchronized(guard) {
            if (closed || previousLevel != null) return
            val level = command("getprop", PROPERTY)
            if (level == VERBOSE) return
            command("setprop", PROPERTY, VERBOSE)
            previousLevel = level
        }
    }

    private fun listenLogcat() {
        val startedAt = System.currentTimeMillis()
        val process = synchronized(guard) {
            if (closed) return
            ProcessBuilder(
                "/system/bin/logcat", "-b", "main", "-b", "system",
                "-v", "threadtime", "-v", "epoch", "-v", "usec", "-v", "uid", "-v", "printable",
                "-T", "1", "InputReader:V", "*:S",
            ).redirectErrorStream(true).start().also { logcat = it }
        }
        Log.i(TAG, "started the InputReader logcat stream")
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.takeWhile { !closed }.forEach { line ->
                    val event = ActionKeyEvent.parse(line) ?: return@forEach
                    synchronized(guard) {
                        if (closed) return@forEach
                        val age = System.currentTimeMillis() - event.timeMs
                        if (event.timeMs < startedAt || age !in 0..MAX_EVENT_DELAY_MS) {
                            resetGesture()
                            return@forEach
                        }
                        acceptEvent(event)
                    }
                }
            }
        } finally {
            synchronized(guard) {
                logcat = null
                resetGesture()
            }
            process.destroy()
        }
    }

    private fun acceptEvent(event: ActionKeyEvent) {
        dispatcher.onEvent(event, SystemClock.uptimeMillis())?.let(::dispatch)
        handler.removeCallbacks(finishSequence)
        dispatcher.sequenceDeadline?.let { handler.postAtTime(finishSequence, it) }
    }

    private fun resetGesture() {
        dispatcher.reset()
        handler.removeCallbacks(finishSequence)
    }

    private fun dispatch(gesture: ActionKeyGesture) {
        if (!dispatching.compareAndSet(false, true)) return
        runtime.scope.launch {
            try {
                if (closed || runtime.lifecycle.state != DaemonState.SERVING) return@launch
                when (gesture.actionIn(runtime.hydration.state) ?: return@launch) {
                    ActionKeyAction.TOGGLE_DOCK -> {
                        if (!runtime.bridge.closeDockFromActionKey()) {
                            val openedInPane = try {
                                runtime.tasks.dockSplit.openInFocusedPane()
                            } catch (failure: RpcException) {
                                Log.w(TAG, "could not open Dock in the focused pane", failure)
                                false
                            }
                            if (!openedInPane) startActivityWithAm(AssistantSettings.DOCK_COMPONENT)
                        }
                    }
                    ActionKeyAction.DEHYDRATE ->
                        runtime.bridge.requestActionKey(Endpoints.BRIDGE_METHOD_ACTION_KEY_DEHYDRATE)
                    ActionKeyAction.HYDRATE -> runtime.hydration.requestHydrateFromActionKey()
                    ActionKeyAction.TEARDOWN ->
                        runtime.bridge.requestActionKey(Endpoints.BRIDGE_METHOD_ACTION_KEY_TEARDOWN)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not dispatch Action Key ${gesture.name.lowercase()}", failure)
            } finally {
                dispatching.set(false)
            }
        }
    }

    private fun command(name: String, vararg args: String): String {
        val process = ProcessBuilder("/system/bin/$name", *args).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IOException("$name timed out")
            }
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            if (process.exitValue() != 0) throw IOException("$name failed: $output")
            return output
        } finally {
            process.destroy()
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-action-key"
        const val PROPERTY = "log.tag.InputReader"
        const val VERBOSE = "VERBOSE"
        const val COMMAND_TIMEOUT_MS = 2_000L
        const val MAX_EVENT_DELAY_MS = 1_000L
        const val RETRY_MS = 2_000L
    }
}
