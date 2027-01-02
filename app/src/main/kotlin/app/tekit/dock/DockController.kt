package app.tekit.dock

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.UserManager
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.content.ContextCompat
import app.tekit.DaemonRegistry
import app.tekit.InstallActivity
import app.tekit.SettingsActivity
import app.tekit.TekitAccessibilityService
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.RecentTask
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.ui.LauncherApp
import app.tekit.ui.loadLauncherApps
import app.tekit.ui.toImageBitmap
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val TAG = "Dock"
private const val STUDENT_HOMEWORK_PACKAGE = "com.iflytek.student.hd"

/** What the recent-task area of the dock shows. */
internal sealed interface DockTasks {
    data object Loading : DockTasks
    data class Ready(val board: DockBoard) : DockTasks
    /** The recents list comes from tekit-daemon; without it only the app grid works. */
    data class Unavailable(val message: String) : DockTasks
}

/** A package's icon and the seed color of its tiles. */
internal data class TileIcon(val image: ImageBitmap, val seed: Int)

/** A card's screen and the tint its tile takes from it. */
internal data class DockThumbnail(val image: ImageBitmap, val tint: TileTint)

internal data class DockUiState(
    val tasks: DockTasks = DockTasks.Loading,
    val apps: AppGrid? = null,
    /** Card icons keyed by [iconKey]. */
    val icons: Map<String, TileIcon> = emptyMap(),
    /** Card thumbnails keyed by [DockCard.key]; a missing key shows the icon placeholder. */
    val thumbnails: Map<String, DockThumbnail> = emptyMap(),
    /** Pins live in the history, which is readable only after unlock. */
    val canPin: Boolean = false,
)

/**
 * The dock's state, owned by the process rather than by the dock's window: tekit stays resident,
 * so icons, their colors, labels, the app grid and thumbnails outlive each opening. Card screens,
 * icons and their seeds also survive a process restart in [DockCache]. Package changes drop what
 * they may have changed; a thumbnail is re-read only when the system rewrote the snapshot. A
 * refresh reads the recents list and folds the UsageStats switches since the last one into
 * [DockHistory]. All state changes happen on the main thread.
 */
internal object DockController {
    private const val PACKAGE_SETTLE_MS = 500L

    /**
     * Snapshot reads use the daemon's one synchronous call, so each one holds a thread until the
     * daemon answers (bounded by the client watchdog); keep the fan-out small.
     */
    private const val SNAPSHOT_READERS = 2

    /** Cache decodes are bounded too; a cold dock can otherwise keep every screen in flight. */
    private const val CACHE_READERS = 4

    /** A snapshot is halved until its longer side is at most this. */
    private const val THUMBNAIL_MAX_SIDE = 1200

    /** Transient Tekit Activities are hidden from cards and foreground history. */
    private val HIDDEN_ACTIVITIES = setOf(
        "${Endpoints.APP_PACKAGE}/${Endpoints.DOCK_ACTIVITY}",
        "${Endpoints.APP_PACKAGE}/${Endpoints.PANE_DOCK_ACTIVITY}",
        "${Endpoints.APP_PACKAGE}/${Endpoints.SPLIT_DOCK_ACTIVITY}",
        "${Endpoints.APP_PACKAGE}/${InstallActivity::class.java.name}",
    )

    /** The vendor engineering mode is the page the activation drives; it never gets a card. */
    private val HIDDEN_PACKAGES = setOf(Endpoints.ENGINEER_MODE_PACKAGE)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** One writer, so saves land in the order the history changed. */
    private val saves = Dispatchers.IO.limitedParallelism(1)

    private lateinit var app: Application
    private lateinit var runtime: ProductRuntime
    private var started = false
    private val mutableState = MutableStateFlow(DockUiState())
    val state: StateFlow<DockUiState> = mutableState.asStateFlow()

    /** Credential-encrypted storage; null before unlock, when the dock shows tasks only. */
    private var store: DockHistoryStore? = null
    private var cache: DockCache? = null
    private var history = DockHistory()

    /** The last recents list; closing cards re-presents it at once. */
    private var tasks: List<RecentTask> = emptyList()
    private var launcherApps: List<LauncherApp>? = null
    private val labels = ConcurrentHashMap<String, PackageLabel>()

    /** `lastUpdateTime` by package; a package broadcast clears the table. */
    private val fingerprints = ConcurrentHashMap<String, Long>()

    /** The snapshot file time each thumbnail was read at, by [DockCard.key]. */
    private val thumbnailTimes = mutableMapOf<String, Long>()

    private var refreshJob: Job? = null
    private var packagesJob: Job? = null
    private var thumbnailJob: Job? = null

    /** True until the persisted state is loaded and while the App is in dehydration. */
    private fun blocked(): Boolean =
        !::runtime.isInitialized || !runtime.configLoaded || runtime.state.notHydrated

    /** [label] is null for a package that is not installed. */
    private data class PackageLabel(val label: String?)

    fun start(application: Application, productRuntime: ProductRuntime) {
        if (started) return
        started = true
        app = application
        runtime = productRuntime
        val changes = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = reloadPackages()
        }
        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        val locale = IntentFilter(Intent.ACTION_LOCALE_CHANGED)
        for (filter in listOf(packages, locale)) {
            ContextCompat.registerReceiver(app, changes, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        reloadPackages()
        runWhenUnlocked(app) { scope.launch { openHistory() } }
        scope.launch {
            runtime.snapshotFlow
                .map { it.stateLoaded && !it.state.notHydrated }
                .distinctUntilChanged()
                .collect { normal ->
                    if (!normal) {
                        refreshJob?.cancel()
                        packagesJob?.cancel()
                        thumbnailJob?.cancel()
                        return@collect
                    }
                    reloadPackages()
                    if (DaemonRegistry.isConnected()) refresh()
                }
        }
        // A handshake publishes the daemon status only after the App session exists, so the first
        // refresh runs when the daemon can actually answer.
        scope.launch {
            runtime.snapshotFlow
                .map { it.daemonStatus != null }
                .distinctUntilChanged()
                .collect { ready -> if (ready) refresh() }
        }
        scope.launch {
            runtime.snapshotFlow
                .map { it.state.config.allowBluetooth }
                .distinctUntilChanged()
                .collect { presentApps() }
        }
    }

    /** A new window must not offer the board of the last opening: the covered app has changed. */
    fun beginOpening() {
        refreshJob?.cancel()
        mutableState.update { it.copy(tasks = DockTasks.Loading) }
        if (blocked()) return
    }

    fun refresh() {
        refreshJob?.cancel()
        if (blocked()) {
            refreshJob = null
            mutableState.update { it.copy(tasks = DockTasks.Loading) }
            return
        }
        refreshJob = scope.launch {
            try {
                if (blocked()) return@launch
                coroutineScope {
                    val now = System.currentTimeMillis()
                    val switches = async { store?.let { foregroundSwitches(now) } }
                    tasks = runtime.daemonClient.recentTasks().tasks
                    ingest(switches.await(), now)
                }
            } catch (failure: RpcException) {
                if (blocked()) return@launch
                mutableState.update { it.copy(tasks = DockTasks.Unavailable(unavailableMessage(failure))) }
                return@launch
            }
            if (blocked()) return@launch
            presentApps()
            present()
        }
    }

    /** Brings a task card to the front or launches a recent app's card again. */
    fun open(card: DockCard, onDone: () -> Unit) {
        if (blocked()) return
        scope.launch {
            val state = card.state
            if (state is DockCardState.Task && (state.running || card.packageName != STUDENT_HOMEWORK_PACKAGE)) {
                try {
                    runtime.daemonClient.taskStart(state.taskIds.first())
                } catch (failure: RpcException) {
                    if (failure.code != ErrorCode.NOT_FOUND) {
                        Log.w(TAG, "could not bring task ${state.taskIds.first()} to the front", failure)
                        refresh()
                        return@launch
                    }
                    app.launchPackage(card.packageName)
                }
            } else {
                app.launchPackage(card.packageName)
            }
            onDone()
        }
    }

    /**
     * Remembers a launch from the app grid; the launch itself is the caller's. The Bluetooth
     * shortcut is not a package, so it leaves no record.
     */
    fun launchedFromDrawer(packageName: String) {
        if (packageName == BLUETOOTH_SHORTCUT) return
        updateHistory { Frecency.launchedFromDrawer(it, packageName, System.currentTimeMillis()) }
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

    /** Closes every task the dock shows; recent cards and the app behind the dock stay. */
    fun closeAll() {
        val board = (mutableState.value.tasks as? DockTasks.Ready)?.board ?: return
        removeTasks(board.cards.mapNotNull { it.state as? DockCardState.Task }.flatMap { it.taskIds })
    }

    fun setPinned(packageName: String, pinned: Boolean) {
        updateHistory { it.withPin(packageName, pinned) }
        presentApps()
    }

    /** Gives the pinned apps the given order; pins left out keep their place. */
    fun reorderPinned(order: List<String>) {
        updateHistory { it.withPinnedOrder(order) }
        presentApps()
    }

    private fun forget(packageName: String) {
        updateHistory { Frecency.forget(it, packageName) }
        presentApps()
        scope.launch { present() }
    }

    private suspend fun openHistory() {
        val opened = DockHistoryStore(app)
        history = try {
            withContext(Dispatchers.IO) { opened.read() }
        } catch (failure: IllegalStateException) {
            Log.e(TAG, "the dock history is unavailable", failure)
            return
        }
        store = opened
        cache = DockCache(opened.cacheRoot)
        withContext(Dispatchers.IO) {
            try {
                opened.deleteLegacyThumbnails()
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not remove the old dock thumbnails", failure)
            }
        }
        mutableState.update { it.copy(canPin = true) }
        // Before unlock the package manager hides the apps that are not direct-boot aware.
        reloadPackages()
        if (DaemonRegistry.isConnected()) refresh()
    }

    private fun updateHistory(transform: (DockHistory) -> DockHistory) {
        val store = store ?: return
        val updated = transform(history)
        history = updated
        scope.launch(saves) {
            try {
                store.save(updated)
            } catch (failure: IOException) {
                Log.w(TAG, "could not save the dock history", failure)
            }
        }
    }

    /** Re-reads labels, icons and the app grid; one app update sends several broadcasts. */
    private fun reloadPackages() {
        packagesJob?.cancel()
        if (blocked()) return
        packagesJob = scope.launch {
            if (blocked()) return@launch
            if (launcherApps != null) delay(PACKAGE_SETTLE_MS)
            val apps = withContext(Dispatchers.IO) { loadLauncherApps(app) }
            launcherApps = apps
            labels.clear()
            fingerprints.clear()
            mutableState.update { it.copy(icons = emptyMap()) }
            presentApps()
            if (mutableState.value.tasks is DockTasks.Ready) present()
        }
    }

    private fun presentApps() {
        if (blocked()) return
        val loaded = launcherApps ?: return
        val bluetooth = runtime.state.config.allowBluetooth
        val apps = loaded.filter { bluetooth || it.packageName != BLUETOOTH_SHORTCUT }
        mutableState.update { it.copy(apps = AppGrid.arrange(apps, history, System.currentTimeMillis())) }
    }

    /** Drops the tasks from the dock at once and removes them; the list is re-read if one fails. */
    private fun removeTasks(taskIds: List<Int>) {
        if (blocked()) return
        val ids = taskIds.toSet()
        tasks = tasks.filterNot { it.taskId in ids }
        scope.launch {
            if (blocked()) return@launch
            present()
            var failed = false
            for (taskId in taskIds) {
                try {
                    runtime.daemonClient.taskRemove(taskId)
                } catch (failure: RpcException) {
                    Log.w(TAG, "could not remove task $taskId", failure)
                    failed = true
                }
            }
            if (failed) refresh()
        }
    }

    /**
     * The foreground switches since the last read. Without them the dock still works on the stored
     * history, so a failed read is logged and the cursor stays put.
     */
    private suspend fun foregroundSwitches(now: Long): ForegroundSwitches? = try {
        runtime.daemonClient.foregroundSwitches(
            since = history.usageUntil ?: (now - Frecency.FORGET_AFTER_MS),
            ignoredActivities = HIDDEN_ACTIVITIES.toList(),
        )
    } catch (failure: RpcException) {
        Log.w(TAG, "could not read foreground switches", failure)
        null
    }

    private suspend fun ingest(switches: ForegroundSwitches?, now: Long) {
        val roots = tasks.map { it.packageName }.toSet()
        val known = history.packages.map { it.packageName } + history.pinned + roots
        val installed = withContext(Dispatchers.IO) { known.filter(::isInstalled).toSet() }
        updateHistory { history ->
            val ingested = if (switches == null) {
                history
            } else {
                Frecency.ingest(history, switches.until, switches.switches, roots)
            }
            Frecency.prune(ingested, now) { it in installed }
        }
    }

    private suspend fun present() {
        if (blocked()) return
        val input = DockInput(
            tasks = tasks,
            history = history,
            now = System.currentTimeMillis(),
            hiddenActivities = HIDDEN_ACTIVITIES,
            hiddenPackages = HIDDEN_PACKAGES,
            appLabel = ::label,
            installed = ::isInstalled,
            primaryAppPackage = TekitAccessibilityService.lastPrimaryAppPackage(),
            floatingTaskIds = runtime.floatingWindows.taskIds(),
        )
        val board = withContext(Dispatchers.IO) { DockPresenter.present(input) }
        if (blocked()) return
        val keys = board.cards.map { it.key }.toSet()
        thumbnailTimes.keys.retainAll(keys)
        // A quiet refresh produces an equal board; keeping the instance avoids a recomposition and
        // leaves the tiles in the layout they were already placed in.
        if ((mutableState.value.tasks as? DockTasks.Ready)?.board != board) {
            mutableState.update { state ->
                state.copy(tasks = DockTasks.Ready(board), thumbnails = state.thumbnails.filterKeys { it in keys })
            }
        }
        loadThumbnails(board.cards)
        loadIcons(board.cards + listOfNotNull(board.covered))
        pruneCache(board)
    }

    /**
     * Shows the cached screen first, then re-reads the snapshots that changed since they were
     * loaded, the previous task's first. Every live screen refreshes the card cache; the latest
     * snapshot of an offered app is mirrored for its future recent card.
     */
    private fun loadThumbnails(cards: List<DockCard>) {
        val cache = cache
        thumbnailJob?.cancel()
        thumbnailJob = scope.launch {
            val newestTask = tasks.groupBy { it.packageName }.mapValues { (_, group) ->
                group.maxBy { it.lastActiveAt }.taskId
            }
            val readers = Semaphore(SNAPSHOT_READERS)
            val cacheReaders = Semaphore(CACHE_READERS)
            for (card in cards) {
                launch {
                    if (cache != null) {
                        cacheReaders.withPermit { loadCachedThumbnail(cache, card) }
                    }
                    readers.withPermit {
                        val state = card.state
                        if (state is DockCardState.Task) {
                            val taskId = state.taskIds.first()
                            loadSnapshot(card, taskId, keep = newestTask[card.packageName] == taskId)
                        }
                    }
                }
            }
        }
    }

    /** A cached screen is shown until the live snapshot proves it stale. */
    private suspend fun loadCachedThumbnail(cache: DockCache, card: DockCard) {
        // The process already decoded this card; only a cold state or a rebuilt key needs the file.
        if (mutableState.value.thumbnails.containsKey(card.key)) return
        val cached = withContext(Dispatchers.IO) { cache.thumbnail(card.key) } ?: return
        publishThumbnail(card, cached.time, DockThumbnail(cached.image, cached.tint))
    }

    /** An app without a snapshot (or with a stale one) keeps the icon placeholder. */
    private suspend fun loadSnapshot(card: DockCard, taskId: Int, keep: Boolean) {
        val loaded = thumbnailTimes[card.key]
        val read = try {
            withContext(Dispatchers.IO) {
                val descriptor = runtime.daemonClient.openTaskSnapshot(taskId) ?: return@withContext null
                readSnapshot(descriptor, loaded)
            }
        } catch (failure: IOException) {
            Log.w(TAG, "could not read the snapshot of task $taskId", failure)
            return
        }
        val (time, jpeg) = read ?: return
        val thumbnail = withContext(Dispatchers.Default) { decodeThumbnail(jpeg) } ?: return
        if (!publishThumbnail(card, time, thumbnail)) return
        keepThumbnail(card, time, thumbnail.image, thumbnail.tint, keep)
    }

    /** The snapshot and its file time, or null when that is still the [loaded] one. */
    private fun readSnapshot(descriptor: ParcelFileDescriptor, loaded: Long?): Pair<Long, ByteArray>? =
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            val modified = try {
                Os.fstat(descriptor.fileDescriptor).st_mtim
            } catch (failure: ErrnoException) {
                throw IOException(failure)
            }
            val time = modified.tv_sec * 1000 + modified.tv_nsec / 1_000_000
            if (time == loaded) null else time to stream.readBytes()
        }

    /**
     * Publishes a screen unless a newer one is already shown. A cache hit and the live snapshot
     * can race; the file time decides, so an older decode never replaces the newer image.
     */
    private fun publishThumbnail(card: DockCard, time: Long, thumbnail: DockThumbnail): Boolean {
        val known = thumbnailTimes[card.key]
        if (known != null) {
            if (time < known) return false
            if (time == known && mutableState.value.thumbnails.containsKey(card.key)) return false
        }
        thumbnailTimes[card.key] = time
        mutableState.update { it.copy(thumbnails = it.thumbnails + (card.key to thumbnail)) }
        return true
    }

    private fun decodeThumbnail(jpeg: ByteArray): DockThumbnail? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > THUMBNAIL_MAX_SIDE) {
            options.inSampleSize *= 2
        }
        // Screens are opaque and stay in memory; half the size is worth the color depth.
        options.inPreferredConfig = Bitmap.Config.RGB_565
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
        return dockThumbnail(bitmap)
    }

    /** Writes the card's screen, and the offered app's mirror for a recent card, in save order. */
    private suspend fun keepThumbnail(
        card: DockCard,
        time: Long,
        image: ImageBitmap,
        tint: TileTint,
        keepForRecent: Boolean,
    ) {
        val cache = cache ?: return
        withContext(saves) {
            try {
                val bytes = cache.thumbnailBytes(image) ?: return@withContext
                cache.keepThumbnail(card.key, bytes, time, tint)
                if (keepForRecent && history.packages.any { it.packageName == card.packageName && history.offers(it) }) {
                    cache.keepThumbnail(recentKey(card.packageName), bytes, time, tint)
                }
            } catch (failure: IOException) {
                Log.w(TAG, "could not keep the thumbnail of ${card.packageName}", failure)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not keep the thumbnail of ${card.packageName}", failure)
            }
        }
    }

    private suspend fun loadIcons(cards: List<DockCard>) {
        val missing = cards.distinctBy { iconKey(it) }.filter { iconKey(it) !in mutableState.value.icons }
        if (missing.isEmpty()) return
        val cache = cache
        val loaded = coroutineScope {
            missing.map { card ->
                async(Dispatchers.Default) {
                    val key = iconKey(card)
                    val fingerprint = fingerprintOf(card.packageName)
                    val cached = cache?.let { withContext(Dispatchers.IO) { it.icon(key) } }
                    if (cached != null && cached.fingerprint == fingerprint) {
                        return@async key to TileIcon(cached.image, cached.seed)
                    }
                    val icon = icon(card)
                    if (icon != null) {
                        cache?.let { target ->
                            withContext(Dispatchers.IO) {
                                try {
                                    target.keepIcon(key, icon.image, icon.seed, fingerprint)
                                } catch (failure: IOException) {
                                    Log.w(TAG, "could not keep the icon of ${card.packageName}", failure)
                                } catch (failure: RuntimeException) {
                                    Log.w(TAG, "could not keep the icon of ${card.packageName}", failure)
                                }
                            }
                        }
                        key to icon
                    } else {
                        cached?.let { key to TileIcon(it.image, it.seed) }
                    }
                }
            }.awaitAll()
        }
        mutableState.update { it.copy(icons = it.icons + loaded.filterNotNull()) }
    }

    /**
     * The package's `lastUpdateTime`; an icon cached for the same value is still the installed one.
     * A package broadcast clears the table, so a replaced package is read again.
     */
    private fun fingerprintOf(packageName: String): Long = fingerprints.getOrPut(packageName) {
        try {
            @Suppress("DEPRECATION")
            val info = app.packageManager.getPackageInfo(packageName, 0)
            info.lastUpdateTime
        } catch (failure: PackageManager.NameNotFoundException) {
            0L
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the package metadata of $packageName", failure)
            0L
        }
    }

    /** Drops cached screens and icons of cards that are no longer offered. */
    private suspend fun pruneCache(board: DockBoard) {
        val cache = cache ?: return
        val thumbnails = board.cards.mapTo(HashSet()) { it.key }
        history.packages.filter(history::offers).mapTo(thumbnails) { recentKey(it.packageName) }
        val icons = board.cards.mapTo(HashSet()) { iconKey(it) }
        board.covered?.let { icons.add(iconKey(it)) }
        withContext(Dispatchers.IO) {
            cache.pruneThumbnails(thumbnails)
            cache.pruneIcons(icons)
        }
    }

    private fun recentKey(packageName: String): String = "app-$packageName"

    /** A missing or broken icon is shown as the title's first letter. */
    private fun icon(card: DockCard): TileIcon? {
        val packageManager = app.packageManager
        return try {
            val component = card.component?.let(ComponentName::unflattenFromString)
            val drawable = if (component != null) {
                packageManager.getActivityIcon(component)
            } else {
                packageManager.getApplicationIcon(card.packageName)
            }
            val image = drawable.toImageBitmap()
            TileIcon(image, TileColor.seed(image))
        } catch (failure: PackageManager.NameNotFoundException) {
            null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not draw the icon of ${card.packageName}", failure)
            null
        }
    }

    /** tekit's own tasks are its console, named as in the app grid. */
    private fun label(packageName: String): String =
        if (packageName == app.packageName) app.getString(R.string.dock_console) else lookUp(packageName) ?: packageName

    private fun isInstalled(packageName: String): Boolean = lookUp(packageName) != null

    private fun lookUp(packageName: String): String? = labels.getOrPut(packageName) {
        val packageManager = app.packageManager
        try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            PackageLabel(packageManager.getApplicationLabel(info).toString())
        } catch (failure: PackageManager.NameNotFoundException) {
            PackageLabel(null)
        }
    }.label

    private fun unavailableMessage(failure: RpcException): String = when (failure.code) {
        ErrorCode.UNAVAILABLE, ErrorCode.DISCONNECTED -> app.getString(R.string.dock_unavailable)
        else -> app.getString(R.string.dock_failed, failure.describe())
    }
}

internal fun iconKey(card: DockCard): String = card.component ?: card.packageName

/**
 * Runs [action] once credential-encrypted storage is readable. tekit is direct-boot aware, so a
 * component may run before the first unlock; the dock then shows tasks only.
 */
private fun runWhenUnlocked(application: Application, action: () -> Unit) {
    val userManager = application.getSystemService(UserManager::class.java)
    if (userManager == null || userManager.isUserUnlocked) {
        action()
        return
    }
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_UNLOCKED) return
            unregister(application, this)
            action()
        }
    }
    try {
        ContextCompat.registerReceiver(
            application,
            receiver,
            IntentFilter(Intent.ACTION_USER_UNLOCKED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    } catch (failure: RuntimeException) {
        Log.e(TAG, "could not wait for the unlock broadcast", failure)
        return
    }
    // The broadcast may have arrived between the check and the registration.
    if (userManager.isUserUnlocked) {
        unregister(application, receiver)
        action()
    }
}

private fun unregister(application: Application, receiver: BroadcastReceiver) {
    try {
        application.unregisterReceiver(receiver)
    } catch (failure: IllegalArgumentException) {
        Log.w(TAG, "the unlock receiver was not registered", failure)
    }
}

/**
 * Opens an app in a new task. Dock exposes dedicated entry points for the console, Bluetooth
 * settings and the student app's homework screen.
 */
internal fun Context.launchPackage(packageName: String) {
    val intent = when (packageName) {
        this.packageName -> Intent(this, SettingsActivity::class.java)
        BLUETOOTH_SHORTCUT -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        STUDENT_HOMEWORK_PACKAGE -> Intent(Intent.ACTION_VIEW, Uri.parse("com.iflytek.student://homework/homework_desktop_hd"))
            .setPackage(packageName)
        else -> packageManager.getLaunchIntentForPackage(packageName) ?: return
    }
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (failure: ActivityNotFoundException) {
        Log.w(TAG, "could not open $packageName", failure)
    }
}
