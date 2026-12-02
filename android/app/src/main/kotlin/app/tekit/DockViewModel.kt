package app.tekit

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RecentTask
import app.tekit.protocol.RpcException
import app.tekit.protocol.TaskParams
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the recent-task area of the dock shows. */
internal sealed interface DockTasks {
    data object Loading : DockTasks
    data class Ready(val board: DockBoard) : DockTasks
    /** The recents list comes from teksystemd; without it only the app grid works. */
    data class Unavailable(val message: String) : DockTasks
}

internal data class DockUiState(
    val tasks: DockTasks = DockTasks.Loading,
    val apps: AppGrid? = null,
    /** Card icons keyed by [DockCard.component] or, without one, by package name. */
    val icons: Map<String, ImageBitmap?> = emptyMap(),
    /** Card thumbnails keyed by [DockCard.key]; a missing key shows the icon placeholder. */
    val thumbnails: Map<String, ImageBitmap> = emptyMap(),
    /** Tile tints keyed by [DockCard.key]. */
    val tints: Map<String, TileTint> = emptyMap(),
    /** Pins live in the history, which is readable only after unlock. */
    val canPin: Boolean = false,
)

/**
 * The dock's state. Each refresh reads the recents list, folds the UsageStats switches since the
 * last refresh into [DockHistory] and presents both; task thumbnails load one at a time afterwards
 * so their replies never pile up in the binder buffer.
 */
internal class DockViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    /** History lives in credential-encrypted storage; before unlock the dock shows tasks only. */
    private val store: DockHistoryStore? = if (UnlockState.isUnlocked(app)) DockHistoryStore(app) else null

    private val mutableState = MutableStateFlow(DockUiState(canPin = store != null))
    val state: StateFlow<DockUiState> = mutableState.asStateFlow()

    /** The last recents list and history presented; closing cards re-presents them at once. */
    private var tasks: List<RecentTask> = emptyList()
    private var history: DockHistory? = null
    private var launcherApps: List<LauncherApp>? = null
    private var thumbnailJob: Job? = null

    init {
        viewModelScope.launch {
            launcherApps = withContext(Dispatchers.IO) { loadLauncherApps(app) }
            presentApps()
        }
    }

    fun refresh() {
        viewModelScope.launch {
            if (history == null) {
                history = withContext(Dispatchers.IO) { store?.read() } ?: DockHistory()
                presentApps()
            }
            val recent = try {
                SystemdConnection.call(Methods.SystemdRecentTasks, Unit).tasks
            } catch (failure: RpcException) {
                mutableState.update { it.copy(tasks = DockTasks.Unavailable(unavailableMessage(failure))) }
                return@launch
            }
            tasks = recent
            history = readHistory(recent)
            presentApps()
            present()
        }
    }

    /** Brings a task card to the front or launches a recent app's card again. */
    fun open(card: DockCard, onDone: () -> Unit) {
        viewModelScope.launch {
            when (val state = card.state) {
                is DockCardState.Task -> try {
                    SystemdConnection.call(Methods.SystemdTaskStart, TaskParams(state.taskIds.first()))
                } catch (failure: RpcException) {
                    if (failure.code != ErrorCode.NOT_FOUND) {
                        Log.w(TAG, "could not bring task ${state.taskIds.first()} to the front", failure)
                        refresh()
                        return@launch
                    }
                    app.launchPackage(card.packageName)
                }
                DockCardState.Recent -> app.launchPackage(card.packageName)
            }
            onDone()
        }
    }

    /**
     * Remembers a launch from the app grid; the launch itself is the caller's. The dock closes
     * right after, so the write runs outside the view model's scope.
     */
    fun launchedFromDrawer(packageName: String) {
        val store = store ?: return
        val now = System.currentTimeMillis()
        persistScope.launch { store.update { Frecency.launchedFromDrawer(it, packageName, now) } }
    }

    /**
     * Closes a task card (an app launched from the grid stays as a recent card) or, for a recent
     * card, forgets the app.
     */
    fun close(card: DockCard) {
        when (val state = card.state) {
            is DockCardState.Task -> removeTasks(state.taskIds)
            DockCardState.Recent -> forget(card.packageName)
        }
    }

    /** Closes the card's tasks and forgets the app, so it leaves the dock entirely. */
    fun forgetCard(card: DockCard) {
        (card.state as? DockCardState.Task)?.let { removeTasks(it.taskIds) }
        forget(card.packageName)
    }

    /** Closes every task; recent cards stay. */
    fun closeAll() {
        removeTasks(tasks.filter { it.baseActivity !in HIDDEN_ACTIVITIES }.map { it.taskId })
    }

    fun setPinned(packageName: String, pinned: Boolean) {
        val store = store ?: return
        viewModelScope.launch {
            history = withContext(Dispatchers.IO) { store.update { it.withPin(packageName, pinned) } }
            presentApps()
        }
    }

    private fun forget(packageName: String) {
        val store = store ?: return
        viewModelScope.launch {
            history = withContext(Dispatchers.IO) { store.update { Frecency.forget(it, packageName) } }
            presentApps()
            present()
        }
    }

    private fun presentApps() {
        val apps = launcherApps ?: return
        val history = history ?: return
        mutableState.update { it.copy(apps = AppGrid.arrange(apps, history, System.currentTimeMillis())) }
    }

    /** Drops the tasks from the dock at once and removes them; the list is re-read if one fails. */
    private fun removeTasks(taskIds: List<Int>) {
        val ids = taskIds.toSet()
        tasks = tasks.filterNot { it.taskId in ids }
        viewModelScope.launch {
            present()
            var failed = false
            for (taskId in taskIds) {
                try {
                    SystemdConnection.call(Methods.SystemdTaskRemove, TaskParams(taskId))
                } catch (failure: RpcException) {
                    Log.w(TAG, "could not remove task $taskId", failure)
                    failed = true
                }
            }
            if (failed) refresh()
        }
    }

    /**
     * Folds the foreground switches since the last read into the history. Without them the dock
     * still works on the stored history, so a failed read is logged and the cursor stays put.
     */
    private suspend fun readHistory(recent: List<RecentTask>): DockHistory {
        val store = store ?: return DockHistory()
        val stored = withContext(Dispatchers.IO) { store.read() }
        val now = System.currentTimeMillis()
        val params = ForegroundSwitchesParams(
            since = stored.usageUntil ?: (now - Frecency.FORGET_AFTER_MS),
            ignoredActivities = HIDDEN_ACTIVITIES.toList(),
        )
        val switches = try {
            SystemdConnection.call(Methods.SystemdForegroundSwitches, params)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not read foreground switches", failure)
            null
        }
        val roots = recent.map { it.packageName }.toSet()
        return withContext(Dispatchers.IO) {
            store.update { history ->
                val ingested = if (switches == null) {
                    history
                } else {
                    Frecency.ingest(history, switches.until, switches.switches, roots)
                }
                Frecency.prune(ingested, now, ::isInstalled)
            }
        }
    }

    private suspend fun present() {
        val input = DockInput(
            tasks = tasks,
            history = history ?: DockHistory(),
            now = System.currentTimeMillis(),
            hiddenActivities = HIDDEN_ACTIVITIES,
            appLabel = ::label,
            installed = ::isInstalled,
        )
        val board = withContext(Dispatchers.IO) { DockPresenter.present(input) }
        val cards = board.cards
        mutableState.update { it.copy(tasks = DockTasks.Ready(board)) }
        // A tile has its icon's color until its thumbnail arrives.
        loadIcons(cards)
        for (card in cards) if (card.key !in mutableState.value.tints) tint(card)
        loadThumbnails(cards)
    }

    private suspend fun tint(card: DockCard) {
        val state = mutableState.value
        // The current task's screen is never shown, so it does not color the tile either.
        val current = (card.state as? DockCardState.Task)?.current == true
        val tint = withContext(Dispatchers.Default) {
            TileColor.tint(state.icons[iconKey(card)], state.thumbnails[card.key].takeUnless { current })
        }
        mutableState.update { it.copy(tints = it.tints + (card.key to tint)) }
    }

    /**
     * Fetches the missing task snapshots in card order, one request at a time, and reads the kept
     * screens of recent cards. The latest snapshot of a grid-launched app is kept for its recent
     * card. A new presentation restarts the walk; cards that already have a thumbnail are skipped.
     */
    private fun loadThumbnails(cards: List<DockCard>) {
        thumbnailJob?.cancel()
        thumbnailJob = viewModelScope.launch {
            val newestTask = tasks.groupBy { it.packageName }.mapValues { (_, group) ->
                group.maxBy { it.lastActiveAt }.taskId
            }
            for (card in cards) {
                if (card.key in mutableState.value.thumbnails) continue
                val state = card.state
                val jpeg = when {
                    state is DockCardState.Task && !state.current -> taskThumbnail(state.taskIds.first())?.also {
                        if (newestTask[card.packageName] == state.taskIds.first()) keepThumbnail(card.packageName, it)
                    }
                    state is DockCardState.Recent -> store?.let { withContext(Dispatchers.IO) { it.thumbnail(card.packageName) } }
                    else -> null
                } ?: continue
                val bitmap = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }
                    ?: continue
                mutableState.update { it.copy(thumbnails = it.thumbnails + (card.key to bitmap.asImageBitmap())) }
                tint(card)
            }
        }
    }

    /** The task's snapshot, or null when the system kept none. */
    private suspend fun taskThumbnail(taskId: Int): ByteArray? = try {
        val reply = SystemdConnection.call(Methods.SystemdTaskThumbnail, TaskParams(taskId))
        Base64.getDecoder().decode(reply.jpegBase64)
    } catch (failure: RpcException) {
        if (failure.code != ErrorCode.NOT_FOUND) Log.w(TAG, "could not read the snapshot of task $taskId", failure)
        null
    }

    private suspend fun keepThumbnail(packageName: String, jpeg: ByteArray) {
        val store = store ?: return
        withContext(Dispatchers.IO) {
            try {
                store.keepThumbnail(packageName, jpeg)
            } catch (failure: IOException) {
                Log.w(TAG, "could not keep the thumbnail of $packageName", failure)
            }
        }
    }

    private suspend fun loadIcons(cards: List<DockCard>) {
        val missing = cards.map { iconKey(it) }.distinct().filter { it !in mutableState.value.icons }
        if (missing.isEmpty()) return
        val loaded = withContext(Dispatchers.IO) {
            cards.filter { iconKey(it) in missing }.distinctBy { iconKey(it) }.associate { iconKey(it) to icon(it) }
        }
        mutableState.update { it.copy(icons = it.icons + loaded) }
    }

    private fun icon(card: DockCard): ImageBitmap? {
        val packageManager = app.packageManager
        return try {
            val component = card.component?.let(ComponentName::unflattenFromString)
            val drawable = if (component != null) {
                packageManager.getActivityIcon(component)
            } else {
                packageManager.getApplicationIcon(card.packageName)
            }
            drawable.toImageBitmap()
        } catch (failure: PackageManager.NameNotFoundException) {
            null
        } catch (failure: RuntimeException) {
            null
        }
    }

    /** tekit's own tasks are its console, named as in the app grid. */
    private fun label(packageName: String): String {
        if (packageName == app.packageName) return app.getString(R.string.dock_console)
        return try {
            val info = app.packageManager.getApplicationInfo(packageName, 0)
            app.packageManager.getApplicationLabel(info).toString()
        } catch (failure: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    private fun isInstalled(packageName: String): Boolean = try {
        app.packageManager.getApplicationInfo(packageName, 0)
        true
    } catch (failure: PackageManager.NameNotFoundException) {
        false
    }

    private fun unavailableMessage(failure: RpcException): String = when (failure.code) {
        ErrorCode.UNAVAILABLE, ErrorCode.DISCONNECTED -> app.getString(R.string.dock_unavailable)
        else -> app.getString(R.string.dock_failed, failure.message.orEmpty())
    }

    private companion object {
        const val TAG = "Dock"

        /** Outlives the dock's window for writes that follow a launch. */
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** The dock's own window: never a card, and its resumes are not app switches. */
        val HIDDEN_ACTIVITIES = setOf(Endpoints.ASSISTANT_COMPONENT)
    }
}

internal fun iconKey(card: DockCard): String = card.component ?: card.packageName

/** Opens an app's launcher entry in a new task; tekit's own entry is its console. */
internal fun android.content.Context.launchPackage(packageName: String) {
    val intent = if (packageName == this.packageName) {
        Intent(this, MainActivity::class.java)
    } else {
        packageManager.getLaunchIntentForPackage(packageName) ?: return
    }
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
