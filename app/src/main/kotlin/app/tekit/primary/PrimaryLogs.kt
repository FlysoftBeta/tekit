package app.tekit.primary

import android.content.Context
import android.os.Environment
import android.os.UserManager
import android.util.Log
import app.tekit.UnlockState
import app.tekit.logs.LogBuffer
import app.tekit.logs.LogCollector
import app.tekit.logs.LogDocument
import app.tekit.logs.LogFilter
import app.tekit.logs.LogLines
import app.tekit.logs.LogSession
import app.tekit.logs.LogView
import app.tekit.logs.LogViewBuilder
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The live capture state shown by the log screen. */
internal data class LogCaptureState(
    /** Changes with the stored lines and events. Zero until the log buffer is open. */
    val revision: Long = 0,
    val collecting: Boolean = false,
    val lastError: String? = null,
)

/** Owns the Primary's log storage, capture, read views and saved filter. */
internal class PrimaryLogs(
    private val appContext: Context,
    private val logBufferFile: File,
    private val scope: CoroutineScope,
    private val daemonSession: PrimaryDaemonSession,
    private val record: PrimaryState,
) {
    /** The open log buffer with everything that reads or writes it. */
    private class Logs(
        val buffer: LogBuffer,
        val session: LogSession,
        val collector: LogCollector,
    ) {
        val lines = LogLines(buffer)
        val viewBuilder = LogViewBuilder(buffer)
        val viewLock = Mutex()
    }

    private val mutableLogs = MutableStateFlow(LogCaptureState())
    val state = mutableLogs.asStateFlow()

    private val logsLock = Any()
    private var logsPreparing = false

    @Volatile
    private var openLogs: Logs? = null

    /** Conflated wake-ups for the log page. */
    private val logsRefresh = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        scope.launch {
            for (ignored in logsRefresh) {
                publishLogs()
                delay(LOGS_REFRESH_INTERVAL_MS)
            }
        }
        if (appContext.getSystemService(UserManager::class.java) == null) {
            onLogStorageUnlocked()
        } else {
            UnlockState.runWhenUnlocked(appContext) { onLogStorageUnlocked() }
        }
    }

    fun onDaemonChanged() {
        openLogs?.collector?.onDaemonChanged()
    }

    private fun publishLogs() {
        val logs = openLogs ?: return
        mutableLogs.update {
            it.copy(revision = it.revision + 1, collecting = logs.collector.isCollecting)
        }
    }

    /** Records an event now; throws while capture is not running. */
    fun captureLogNow() {
        requireLogs().collector.captureNow()
        mutableLogs.update { it.copy(lastError = null) }
    }

    /** Drops every stored line and event. */
    fun clearLogs() {
        requireLogs().session.clear()
        publishLogs()
    }

    /** The stored lines under [filter] with the events on them, built on the IO dispatcher. */
    suspend fun logView(filter: LogFilter): LogView =
        withContext(Dispatchers.IO) {
            val logs = requireLogs()
            logs.viewLock.withLock {
                logs.viewBuilder.build(filter, logs.session.events()) { ensureActive() }
            }
        }

    /** Reads the text of the rows of a [LogView]. */
    val logLines: LogLines get() = requireLogs().lines

    /** Saves the filter shared by the log screen and exported log text on the caller's I/O thread. */
    fun setLogFilter(filter: LogFilter) {
        record.persist { it.copy(logFilter = filter) }
    }

    /** The text of one event under the saved filter; null when none of its lines are left. */
    fun logDocument(eventId: Long): LogDocument? {
        val logs = openLogs ?: return null
        val event = logs.session.events().firstOrNull { it.id == eventId } ?: return null
        val view = LogViewBuilder(logs.buffer).build(record.state.logFilter, listOf(event), only = event)
        val range = view.events.firstOrNull() ?: return null
        return LogDocument(view, view.rowsBetween(range.start, range.end), LogLines(logs.buffer))
    }

    fun applyConfig() {
        synchronized(logsLock) {
            openLogs?.collector?.start(record.state.config.logCollect)
        }
    }

    private fun requireLogs(): Logs = openLogs ?: throw IllegalStateException("日志缓冲尚未就绪")

    /** Starts the log storage preparation once; its I/O runs on [Dispatchers.IO]. */
    private fun onLogStorageUnlocked() {
        synchronized(logsLock) {
            if (openLogs != null || logsPreparing) return
            logsPreparing = true
        }
        scope.launch(Dispatchers.IO) { prepareLogStorage() }
    }

    /** Opens the log buffer off the main thread once shared storage is mounted, then starts capture. */
    private suspend fun prepareLogStorage() {
        val mounted = withTimeoutOrNull(STORAGE_MOUNT_TIMEOUT_MS) {
            while (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
                delay(STORAGE_MOUNT_POLL_MS)
            }
        }
        if (mounted == null) Log.w(TAG, "shared storage is not mounted; logs cannot be saved")
        val config = record.state.config.logCollect
        val buffer = try {
            LogBuffer.open(logBufferFile, config.bufferMegabytes * BYTES_PER_MEGABYTE)
        } catch (failure: IOException) {
            Log.w(TAG, "could not open the log buffer: ${failure.describe()}")
            mutableLogs.update { it.copy(lastError = "打开日志缓冲失败：${failure.describe()}") }
            synchronized(logsLock) { logsPreparing = false }
            return
        }
        val session = LogSession(buffer)
        val collector = LogCollector(
            session = session,
            readyAttachment = daemonSession::readyAttachment,
            clientFor = daemonSession::clientFor,
            scope = scope,
            listener = object : LogCollector.Listener {
                override fun onCollectorChanged() {
                    logsRefresh.trySend(Unit)
                }

                override fun onCollectorError(message: String) {
                    mutableLogs.update { it.copy(lastError = message) }
                }
            },
        )
        synchronized(logsLock) {
            openLogs = Logs(buffer, session, collector)
            logsPreparing = false
        }
        applyConfig()
    }

    private companion object {
        const val TAG = "PrimaryLogs"
        const val BYTES_PER_MEGABYTE = 1024L * 1024
        const val LOGS_REFRESH_INTERVAL_MS = 250L
        const val STORAGE_MOUNT_TIMEOUT_MS = 30_000L
        const val STORAGE_MOUNT_POLL_MS = 200L
    }
}
