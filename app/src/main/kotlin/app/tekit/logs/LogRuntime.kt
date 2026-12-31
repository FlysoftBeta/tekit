package app.tekit.logs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Environment
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.tekit.DaemonClient
import app.tekit.protocol.describe
import app.tekit.state.LogCollectConfig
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

/** Capture and storage state observed by the log page. */
internal data class LogsState(
    val revision: Long = 0,
    val collecting: Boolean = false,
    val lastError: String? = null,
)

/** Owns log storage and capture in the Main App process. A null config suspends capture. */
internal class LogRuntime(
    private val context: Context,
    private val file: File,
    private val daemon: DaemonClient,
    private val scope: CoroutineScope,
    private val captureConfig: () -> LogCollectConfig?,
) {
    private class Storage(
        val buffer: LogBuffer,
        val session: LogSession,
        val collector: LogCollector,
    ) {
        val lines = LogLines(buffer)
        val viewBuilder = LogViewBuilder(buffer)
        val viewLock = Mutex()
    }

    private val lock = Any()
    private var preparing = false
    private var unlockReceiver: BroadcastReceiver? = null

    @Volatile
    private var storage: Storage? = null

    private val mutableState = MutableStateFlow(LogsState())
    val state = mutableState.asStateFlow()

    /** A noisy buffer emits at most one refresh per interval. */
    private val refresh = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (ignored in refresh) {
                publish()
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }

    fun resume() {
        synchronized(lock) {
            val config = captureConfig() ?: return
            val opened = storage
            if (opened != null) {
                opened.collector.start(config)
            } else if (!preparing) {
                waitForUnlock(config)
            }
        }
    }

    fun configChanged() {
        synchronized(lock) {
            val collector = storage?.collector ?: return
            val config = captureConfig()
            if (config == null) collector.stop() else collector.start(config)
        }
    }

    fun stop() {
        synchronized(lock) {
            unregisterUnlockReceiver()
            storage?.collector?.stop()
        }
    }

    fun onDaemonChanged(connected: Boolean) {
        synchronized(lock) {
            storage?.collector?.onDaemonChanged(connected)
        }
    }

    fun captureNow() {
        requireStorage().collector.captureNow()
        mutableState.update { it.copy(lastError = null) }
    }

    fun clear() {
        requireStorage().session.clear()
        publish()
    }

    suspend fun view(filter: LogFilter): LogView = withContext(Dispatchers.IO) {
        val opened = requireStorage()
        opened.viewLock.withLock {
            opened.viewBuilder.build(filter, opened.session.events()) { ensureActive() }
        }
    }

    val lines: LogLines get() = requireStorage().lines

    /** The text of an event under the supplied filter, while its lines are still stored. */
    fun document(eventId: Long, filter: LogFilter): LogDocument? {
        val opened = storage ?: return null
        val event = opened.session.events().firstOrNull { it.id == eventId } ?: return null
        val view = LogViewBuilder(opened.buffer).build(filter, listOf(event), only = event)
        val range = view.events.firstOrNull() ?: return null
        return LogDocument(view, view.rowsBetween(range.start, range.end), opened.lines)
    }

    private fun requireStorage(): Storage = storage ?: throw IllegalStateException("日志缓冲尚未就绪")

    private fun publish() {
        val opened = storage ?: return
        mutableState.update {
            it.copy(revision = it.revision + 1, collecting = opened.collector.isCollecting)
        }
    }

    /** Shared storage is available after the first unlock. Called under [lock]. */
    private fun waitForUnlock(config: LogCollectConfig) {
        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager == null || userManager.isUserUnlocked) {
            unregisterUnlockReceiver()
            openAsync(config)
            return
        }
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                synchronized(lock) {
                    if (unlockReceiver !== this) return
                    unregisterUnlockReceiver()
                    captureConfig()?.let(::openAsync)
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            unlockReceiver = receiver
        } catch (failure: RuntimeException) {
            Log.e(TAG, "could not wait for the unlock broadcast: ${failure.describe()}")
            return
        }
        if (userManager.isUserUnlocked) {
            unregisterUnlockReceiver()
            openAsync(config)
        }
    }

    private fun unregisterUnlockReceiver() {
        val receiver = unlockReceiver ?: return
        unlockReceiver = null
        try {
            context.unregisterReceiver(receiver)
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "the unlock receiver was not registered: ${failure.describe()}")
        }
    }

    private fun openAsync(config: LogCollectConfig) {
        preparing = true
        scope.launch(Dispatchers.IO) {
            try {
                openStorage(config)
            } finally {
                synchronized(lock) { preparing = false }
            }
        }
    }

    private suspend fun openStorage(config: LogCollectConfig) {
        val mounted = withTimeoutOrNull(STORAGE_MOUNT_TIMEOUT_MS) {
            while (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
                delay(STORAGE_MOUNT_POLL_MS)
            }
        }
        if (mounted == null) Log.w(TAG, "shared storage is not mounted; logs cannot be saved")
        val buffer = try {
            LogBuffer.open(file, config.bufferMegabytes * BYTES_PER_MEGABYTE)
        } catch (failure: IOException) {
            Log.w(TAG, "could not open the log buffer: ${failure.describe()}")
            mutableState.update { it.copy(lastError = "打开日志缓冲失败：${failure.describe()}") }
            return
        }
        val session = LogSession(buffer)
        val collector = LogCollector(
            session = session,
            daemon = daemon,
            scope = scope,
            listener = object : LogCollector.Listener {
                override fun onCollectorChanged() {
                    refresh.trySend(Unit)
                }

                override fun onCollectorError(message: String) {
                    mutableState.update { it.copy(lastError = message) }
                }
            },
        )
        synchronized(lock) {
            storage = Storage(buffer, session, collector)
            captureConfig()?.let(collector::start)
        }
    }

    private companion object {
        const val TAG = "LogRuntime"
        const val BYTES_PER_MEGABYTE = 1024L * 1024
        const val REFRESH_INTERVAL_MS = 250L
        const val STORAGE_MOUNT_TIMEOUT_MS = 30_000L
        const val STORAGE_MOUNT_POLL_MS = 200L
    }
}
