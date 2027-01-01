package app.tekit.daemon

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import app.tekit.protocol.DockPanePosition
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.DockSplitPick
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.DockSplitStart
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.FloatingAvailability
import app.tekit.protocol.FloatingDisplayTask
import app.tekit.protocol.FloatingLaunchLayout
import app.tekit.protocol.FloatingOrientation
import app.tekit.protocol.HydrationState
import app.tekit.protocol.LiveFloatOpen
import app.tekit.protocol.ResizableActivitiesSettings
import app.tekit.protocol.RpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Android 9's task manager owns the split and divider. Dock temporarily occupies a task in it. */
internal class DockSplitScreen(private val runtime: DaemonRuntime, private val tasks: SystemTasks) {
    private val displayManager get() = runtime.system.getSystemService(DisplayManager::class.java)
    private val liveFloats = ConcurrentHashMap<IBinder, LiveFloat>()
    private val activityResizeMode by lazy { runCatching { ActivityInfo::class.java.getField("resizeMode") }.getOrNull() }
    private var primaryFocusHandoff: Job? = null

    fun usesFullSnapshot(taskId: Int): Boolean = liveFloats.values.any { it.taskId == taskId }

    @Synchronized
    fun openLiveFloat(params: LiveFloatOpen, surface: Surface, owner: IBinder): Int = withManager { am ->
        if (owner in liveFloats.keys) reject("This floating display is already open")
        checkLiveSurface(surface, params.width, params.height, params.densityDpi)
        val requested = params.taskId?.let { id -> tasks.recentTasks().tasks.firstOrNull { it.taskId == id } }
        val packageName = params.packageName ?: requested?.packageName
            ?: reject("The selected task is no longer in Recents")
        if (requested != null && requested.packageName != packageName) reject("The selected task belongs to another app")
        val main = stacks(am)
        val source = main.firstOrNull {
            if (requested != null) it.contains(requested.taskId)
            else it.topTaskUser == Endpoints.USER_ID && it.topActivity?.packageName == packageName
        }
        val target = DockSplitApp(packageName, requested?.taskId ?: source?.topTaskId)
        val targetId = target.taskId
        val primaryTask = primaryTaskAfterFloating(main, targetId)
        val launchIntent = launcherIntent(target)
        val rootActivity = launchIntent?.component
            ?: requested?.baseActivity?.let(ComponentName::unflattenFromString)
            ?: source?.rootActivity(targetId)
        if (rootActivity == studentHomeDispatcher || source?.isHome == true) {
            reject("Home activities cannot open on a floating display")
        }
        if (liveFloats.values.any { active ->
                if (targetId != null) active.taskId == targetId else active.packageName == packageName
            }) reject("This task already has a floating window")
        if (source != null && source.mode != FULLSCREEN) {
            reject("Open the selected task in fullscreen first")
        }
        primaryFocusHandoff?.cancel()
        val manager = displayManager ?: reject("The display service is unavailable")
        val windowManager = runtime.session?.windowManager ?: reject("The window service is unavailable")
        val display = LiveFloatingDisplay.create(manager, surface, params)
        val death = IBinder.DeathRecipient {
            Thread({
                runCatching { finishLiveFloat(owner) }
                    .onFailure { Log.w(TAG, "Could not recover the always-on-top task", it) }
            }, "tekit-live-owner").start()
        }
        val active = LiveFloat(death, packageName, targetId, display)
        liveFloats[owner] = active
        try {
            owner.linkToDeath(death, 0)
            val initialSize = Point()
            val readyAt = SystemClock.uptimeMillis() + 1_000L
            do {
                windowManager.getInitialDisplaySize(display.id, initialSize)
                if (initialSize.x > 0 && initialSize.y > 0) break
                SystemClock.sleep(20)
            } while (SystemClock.uptimeMillis() < readyAt)
            display.configure(surface, params.width, params.height, params.densityDpi)
            val launch = launchOptions(FULLSCREEN).setLaunchDisplayId(display.id)
            if (targetId != null) {
                val result = am.startActivityFromRecents(targetId, launch.toBundle())
                if (result < 0) reject("Android refused to open the selected task ($result)")
            } else {
                startActivity(am, requireNotNull(launchIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), launch.toBundle())
            }
            val opened = waitForStack(am, display.id) { it.topTaskUser == Endpoints.USER_ID && it.shows(target) }
                ?: reject("Android could not open the selected task on the floating display")
            val taskId = opened.topTaskIdFor(target)
            active.taskId = taskId
            if (primaryTask != null && primaryTask != taskId) restorePrimaryFocus(owner, active, primaryTask)
            taskId
        } catch (failure: Exception) {
            runCatching { finishLiveFloat(owner) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun primaryTaskAfterFloating(stacks: List<Stack>, floatingTask: Int?): Int? {
        // Pie reports stacks from front to back. Walk each app stack from its top task down.
        val front = stacks.firstOrNull { (it.isHome && it.visible) || it.appTasks().any() } ?: return null
        if (front.isHome) return null
        return stacks.asSequence().flatMap { it.appTasks() }.firstOrNull { it != floatingTask }
    }

    private fun restorePrimaryFocus(owner: IBinder, active: LiveFloat, taskId: Int) {
        primaryFocusHandoff = runtime.scope.launch {
            val deadline = SystemClock.uptimeMillis() + PRIMARY_HANDOFF_MS
            var homeObserved = false
            try {
                while (SystemClock.uptimeMillis() < deadline) {
                    delay(PRIMARY_HANDOFF_POLL_MS)
                    synchronized(this@DockSplitScreen) {
                        if (liveFloats[owner] !== active) return@launch
                        withManager { am ->
                            val main = stacks(am)
                            if (main.none { taskId in it.appTasks() }) return@launch
                            val front = main.firstOrNull { it.visible && it.topActivity != null }
                            if (front?.isHome == true && front.topTaskUser == Endpoints.USER_ID && homeObserved) {
                                val manager = runtime.system.getSystemService(ActivityManager::class.java)
                                manager?.moveTaskToFront(taskId, ActivityManager.MOVE_TASK_NO_USER_ACTION)
                                return@launch
                            }
                            if (front != null && !front.isHome && !front.isDock && !front.isToolbarRedirect &&
                                front.topTaskId != taskId) return@launch
                            // Let a transient toolbar activity finish before recovering the main display.
                            homeObserved = front?.isHome == true
                        }
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Could not restore primary display focus behind the floating window", failure)
            }
        }
    }

    @Synchronized
    fun configureLiveFloat(owner: IBinder, surface: Surface?, width: Int, height: Int, densityDpi: Int) {
        val active = liveFloats[owner] ?: reject("The floating display is closed")
        if (surface != null) checkLiveSurface(surface, width, height, densityDpi)
        active.display.configure(surface, width, height, densityDpi)
    }

    private fun checkLiveSurface(surface: Surface, width: Int, height: Int, densityDpi: Int) {
        if (!surface.isValid || width !in 1..4096 || height !in 1..4096 || densityDpi !in 1..960) {
            reject("Invalid floating display surface")
        }
    }

    @Synchronized
    fun finishLiveFloat(owner: IBinder, foreground: Boolean = true) {
        val active = liveFloats[owner] ?: return
        val am = tasks.activityManager()
        val hosted = stacks(am, active.display.id).filter { it.taskIds.isNotEmpty() }
        val taskIds = hosted.flatMap { stack -> stack.taskIds.filter(stack::contains) }
        if (foreground) {
            taskIds.forEach { reparentToFullscreen(am, it) }
        } else {
            if (hosted.any { stack -> !stack.taskIds.all(stack::contains) }) reject("The floating display contains another user's task")
            hosted.forEach { am.moveTasksToFullscreenStack(it.id, false) }
        }
        val deadline = SystemClock.uptimeMillis() + 2500L
        while (stacks(am, active.display.id).any { it.taskIds.isNotEmpty() }) {
            if (SystemClock.uptimeMillis() >= deadline) {
                throw RpcException(ErrorCode.UNAVAILABLE, "Android is still closing the floating task")
            }
            SystemClock.sleep(50)
        }
        val main = stacks(am)
        if (taskIds.any { id -> main.none { it.contains(id) } }) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Android did not return the floating task to the main display")
        }
        liveFloats.remove(owner)
        runCatching { owner.unlinkToDeath(active.death, 0) }
        if (taskIds.isEmpty()) {
            active.display.release()
        } else {
            // Pie clients can still look up the source display while applying the move.
            runtime.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    delay(DISPLAY_RELEASE_GRACE_MS)
                } finally {
                    runCatching { active.display.release() }
                        .onFailure { Log.w(TAG, "Could not release the migrated floating display", it) }
                }
            }
        }
    }

    @Synchronized
    fun launchLayout(app: DockSplitApp): FloatingLaunchLayout = withManager { am ->
        val requestedId = app.taskId
        val stack = stacks(am).firstOrNull {
            if (requestedId != null) it.contains(requestedId)
            else it.topTaskUser == Endpoints.USER_ID && it.topActivity?.packageName == app.packageName
        }
        val taskId = requestedId ?: stack?.topTaskId
        val bounds = taskId?.let { stack?.taskRect(it) }
        val activity = stack?.topActivity?.takeIf { stack.topTaskId == taskId }
            ?: runCatching { launcherIntent(DockSplitApp(app.packageName))?.component }.getOrNull()
        FloatingLaunchLayout(bounds?.width() ?: 0, bounds?.height() ?: 0, activity?.let(::activityInfo)?.fixedOrientation())
    }

    @Synchronized
    fun liveTasks(): List<FloatingDisplayTask> = withManager { am ->
        val all = allStacks(am)
        liveFloats.values.mapNotNull { active ->
            val id = active.taskId ?: return@mapNotNull null
            val stack = all.firstOrNull { it.displayId == active.display.id && it.contains(id) }
                ?: return@mapNotNull null
            val bounds = stack.taskRect(id)
            val foreground = all.firstOrNull { it.displayId == active.display.id && it.visible && it.topTaskUser == Endpoints.USER_ID }
            val activity = (foreground ?: stack).topActivity
            val info = activity?.let(::activityInfo)
            FloatingDisplayTask(id, bounds.width(), bounds.height(), activity?.flattenToString(), info?.let(::isActivityResizable),
                info.fixedOrientation(), active.display.projection())
        }
    }

    private fun activityInfo(activity: ComponentName): ActivityInfo? = runCatching {
        runtime.system.packageManager.getActivityInfo(activity, 0)
    }.getOrNull()

    private fun isActivityResizable(info: ActivityInfo): Boolean? = runCatching {
        activityResizeMode?.getInt(info)?.let { it != RESIZE_MODE_UNRESIZEABLE }
    }.getOrNull()

    private fun ActivityInfo?.fixedOrientation(): FloatingOrientation? = when (this?.screenOrientation) {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE -> FloatingOrientation.LANDSCAPE
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT -> FloatingOrientation.PORTRAIT
        else -> null
    }

    fun forwardLiveTouch(owner: IBinder, event: MotionEvent) {
        liveFloats[owner]?.display?.forward(event)
    }

    fun updateFloatingTapRegion(owner: IBinder, session: IBinder, window: IBinder,
                                left: Int, top: Int, width: Int, height: Int) {
        if (width < 0 || height < 0) return
        liveFloats[owner]?.display?.updateTapRegion(session, window, left, top, width, height)
    }

    fun floatingAvailability(): FloatingAvailability? = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
        runCatching { ResizableActivitiesSettings.availability(runtime.settings::global) }.getOrNull()
    } else {
        FloatingAvailability.UNSUPPORTED
    }

    @Synchronized
    fun finishFloating() {
        for (owner in liveFloats.keys.toList()) {
            runCatching { finishLiveFloat(owner) }
                .onFailure { Log.w(TAG, "Could not return the always-on-top task to fullscreen", it) }
        }
    }

    private fun reparentToFullscreen(am: IActivityManager, taskId: Int) {
        val launch = launchOptions(FULLSCREEN).setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        val result = am.startActivityFromRecents(taskId, launch.toBundle())
        if (result < 0 || waitForStack(am) { it.mode == FULLSCREEN && it.topTaskId == taskId } == null) {
            reject("Android did not move the selected window to fullscreen")
        }
    }

    @Synchronized
    fun start(params: DockSplitStart) = withManager { am ->
        val current = stacks(am)
        if (current.any { it.mode == PRIMARY }) reject("A split screen is already open")
        val app = resolveLaunchTarget(params.app)
        requireNoNativeFreeformTasks(current)
        launch(am, app, launcherIntent(app), FULLSCREEN)
        val first = waitForStack(am) { it.mode == FULLSCREEN && it.shows(app) }
            ?: reject("The first app did not open")
        val firstTaskId = first.topTaskIdFor(app)
        val resizeable = am.getRecentTasks(32, 0, Endpoints.USER_ID)?.list.orEmpty()
            .filterIsInstance<ActivityManager.RecentTaskInfo>()
            .firstOrNull { it.persistentId == firstTaskId }
            ?.let { it.javaClass.getField("supportsSplitScreenMultiWindow").getBoolean(it) }
        if (resizeable == false) reject("The first app does not support split screen")
        val createMode = if (params.side == DockSplitSide.START) 0 else 1
        startSplit(am, firstTaskId, createMode)
    }

    private fun startSplit(am: IActivityManager, taskId: Int, createMode: Int) {
        val current = stacks(am)
        requireNoNativeFreeformTasks(current)
        if (current.any { it.mode == PRIMARY }) reject("A split screen is already open")
        if (current.none { it.mode == FULLSCREEN && it.contains(taskId) && it.taskIds.size == 1 }) {
            reject("The selected task must have its own fullscreen stack")
        }
        try {
            if (!am.setTaskWindowingModeSplitScreenPrimary(taskId, createMode, true, true, null, false)) {
                reject("Android could not start split screen")
            }
            openDock(am, Endpoints.SPLIT_DOCK_ACTIVITY, SECONDARY)
            val opened = waitForStack(am) { it.mode == SECONDARY && it.topActivity == picker }
                ?: reject("Dock did not open in the second pane")
            fitPane(am, opened)
            if (panes(am).none { it.mode == PRIMARY && it.topTaskId == taskId }) {
                reject("The first app left split screen")
            }
        } catch (failure: Exception) {
            try {
                if (panes(am).any { it.mode == PRIMARY && it.topTaskId == taskId }) {
                    am.dismissSplitScreenMode(true)
                }
            } catch (cleanupFailure: Exception) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    @Synchronized
    fun pick(params: DockSplitPick) = withManager { am ->
        val stacks = stacks(am)
        requireNoNativeFreeformTasks(stacks)
        val panes = stacks.filter { it.mode == PRIMARY || it.mode == SECONDARY }
        val dock = panes.firstOrNull { it.topTaskId == params.dockTaskId && it.isDock }
            ?: reject("Dock's pane is no longer open")
        val primaryBefore = panes.firstOrNull { it.mode == PRIMARY && it.visible }
            ?: reject("The primary pane is no longer open")
        if (panes.any { it.mode != dock.mode && it.visible && it.topActivity?.packageName == params.app.packageName }) {
            reject("That app is already open in the other pane")
        }
        val app = resolveLaunchTarget(params.app)
        val intent = launcherIntent(app)
        launch(am, app, intent, dock.mode)
        val opened = waitForStack(am) { it.mode == dock.mode && it.shows(app) }
            ?: reject("The app did not open in this pane")
        fitPane(am, opened, primaryBefore.bounds)
    }

    @Synchronized
    fun cancel(taskId: Int) = withManager { am ->
        if (panes(am).any { it.mode == SECONDARY && it.topTaskId == taskId && it.topActivity == picker }) {
            am.dismissSplitScreenMode(true)
        }
    }

    @Synchronized
    fun followFocus(position: DockPanePosition): Boolean = withManager { am ->
        val panes = panes(am)
        val current = panes.firstOrNull { it.topTaskId == position.dockTaskId && it.topActivity == dockActivity }
            ?: return@withManager false
        val target = panes.firstOrNull {
            it.mode != current.mode && it.visible && it.bounds.contains(position.x, position.y) && !it.isDock
        } ?: return@withManager false
        openDock(am, Endpoints.PANE_DOCK_ACTIVITY, target.mode)
        waitForStack(am) { it.mode == target.mode && it.topActivity == paneDock } != null
    }

    @Synchronized
    fun openInFocusedPane(): Boolean {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) return false
        return withManager { am ->
            val focused = invoke(am, "getFocusedStackInfo")?.let(::stackInfo) ?: return@withManager false
            if (focused.mode != PRIMARY && focused.mode != SECONDARY) return@withManager false
            openDock(am, Endpoints.PANE_DOCK_ACTIVITY, focused.mode)
            waitForStack(am) { it.mode == focused.mode && it.topActivity == paneDock } != null
        }
    }

    private fun launcherIntent(app: DockSplitApp): Intent? {
        if (app.packageName == Endpoints.APP_PACKAGE || app.packageName == Endpoints.ENGINEER_MODE_PACKAGE) {
            reject("This entry cannot open in split screen")
        }
        if (app.taskId != null) return null
        val packages = runtime.packages ?: throw RpcException(ErrorCode.UNAVAILABLE, "The App is not attached")
        return packages.launcherIntentOnPie(app.packageName)
    }

    private fun resolveLaunchTarget(app: DockSplitApp): DockSplitApp {
        val id = app.taskId ?: return app
        val recent = tasks.recentTasks().tasks.firstOrNull { it.taskId == id }
        if (recent != null && recent.packageName != app.packageName) reject("The selected task belongs to another app")
        return if (recent != null) app else app.copy(taskId = null)
    }

    private fun launch(am: IActivityManager, app: DockSplitApp, intent: Intent?, mode: Int) {
        if (intent != null) {
            startActivity(am, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), mode)
        } else {
            val taskId = requireNotNull(app.taskId)
            val result = am.startActivityFromRecents(taskId, if (mode == FULLSCREEN) null else launchOptions(mode).toBundle())
            if (result < 0) reject("Android refused to open the selected task ($result)")
        }
    }

    private fun openDock(am: IActivityManager, className: String, mode: Int) {
        val intent = Intent().setComponent(ComponentName(Endpoints.APP_PACKAGE, className))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra(Endpoints.EXTRA_DOCK_PANE_ROUTED, true)
        startActivity(am, intent, mode)
    }

    private fun startActivity(am: IActivityManager, intent: Intent, mode: Int) {
        startActivity(am, intent, launchOptions(mode).toBundle())
    }

    private fun startActivity(am: IActivityManager, intent: Intent, options: Bundle) {
        val start = IActivityManager::class.java.methods.single {
            it.name == "startActivityAsUser" && it.parameterTypes.size == 11
        }
        val result = start.invoke(am, null, "android", intent, null, null, null, 0, 0, null,
            options, Endpoints.USER_ID) as Int
        if (result < 0) reject("Android refused to open the activity ($result)")
    }

    private fun launchOptions(mode: Int): ActivityOptions {
        val options = ActivityOptions.makeBasic()
        ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
            .invoke(options, mode)
        return options
    }

    private fun requireNoNativeFreeformTasks(stacks: List<Stack>) {
        // The split transition can affect other stacks on the primary display.
        if (stacks.any { it.mode == FREEFORM && it.taskIds.isNotEmpty() }) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Close Android freeform windows before choosing split-screen apps")
        }
    }

    private fun panes(am: IActivityManager): List<Stack> =
        stacks(am).filter { it.mode == PRIMARY || it.mode == SECONDARY }

    private fun fitPane(am: IActivityManager, opened: Stack, previousPrimaryBounds: Rect? = null) {
        val other = otherPane(am, opened)
        if (opened.fitsBeside(other)) return
        val primaryBounds = if (opened.mode == SECONDARY) other.bounds else previousPrimaryBounds
        if (primaryBounds == null || primaryBounds.isEmpty) reject("Android did not size the split panes")

        // Some Android 9 stacks retain full-display bounds after a task is brought out of recents.
        // Apply the divider's existing bounds and let Android calculate the other pane.
        am.resizeDockedStack(primaryBounds, primaryBounds, null, null, null)
        val resized = waitForStack(am) {
            it.mode == opened.mode && it.topTaskId == opened.topTaskId &&
                panes(am).any { pane -> pane.mode != it.mode && pane.visible && it.fitsBeside(pane) }
        }
        if (resized == null) reject("Android did not size the split panes")
    }

    private fun otherPane(am: IActivityManager, opened: Stack): Stack =
        panes(am).firstOrNull { it.mode != opened.mode && it.visible } ?: reject("The other pane is no longer open")

    private fun stacks(am: IActivityManager, displayId: Int = Display.DEFAULT_DISPLAY): List<Stack> =
        allStacks(am).filter { it.displayId == displayId }

    private fun allStacks(am: IActivityManager): List<Stack> {
        val stacks = invoke(am, "getAllStackInfos") as? List<*> ?: return emptyList()
        return stacks.filterNotNull().map(::stackInfo)
    }

    private fun stackInfo(info: Any): Stack {
        val type = info.javaClass
        val configuration = type.getField("configuration").get(info) as Configuration
        val window = Configuration::class.java.getField("windowConfiguration").get(configuration)!!
        val mode = window.javaClass.getMethod("getWindowingMode").invoke(window) as Int
        val activityType = window.javaClass.getMethod("getActivityType").invoke(window) as Int
        val taskIds = type.getField("taskIds").get(info) as IntArray
        val taskUsers = type.getField("taskUserIds").get(info) as? IntArray
        val taskBounds = type.getField("taskBounds").get(info) as? Array<*>
        return Stack(
            id = type.getField("stackId").getInt(info),
            mode = mode,
            activityType = activityType,
            bounds = type.getField("bounds").get(info) as Rect,
            displayId = type.getField("displayId").getInt(info),
            visible = type.getField("visible").getBoolean(info),
            taskIds = taskIds,
            taskUsers = taskUsers ?: IntArray(0),
            taskNames = (type.getField("taskNames").get(info) as? Array<*>) ?: emptyArray<String>(),
            taskBounds = taskBounds ?: emptyArray<Rect>(),
            topActivity = type.getField("topActivity").get(info) as? ComponentName,
        )
    }

    private fun waitForStack(am: IActivityManager, displayId: Int = Display.DEFAULT_DISPLAY, matches: (Stack) -> Boolean): Stack? {
        val deadline = SystemClock.uptimeMillis() + 1500L
        do {
            stacks(am, displayId).firstOrNull { it.visible && matches(it) }?.let { return it }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        return null
    }

    private fun invoke(am: IActivityManager, method: String): Any? =
        IActivityManager::class.java.getMethod(method).invoke(am)

    private inline fun <T> withManager(block: (IActivityManager) -> T): T {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P || runtime.hydration.state != HydrationState.HYDRATED) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Dock split screen is unavailable")
        }
        return tasks.call("manage Dock split screen") { block(tasks.activityManager()) }
    }

    private fun reject(message: String): Nothing = throw RpcException(ErrorCode.BAD_REQUEST, message)

    private data class LiveFloat(
        val death: IBinder.DeathRecipient,
        val packageName: String,
        @Volatile var taskId: Int?,
        val display: LiveFloatingDisplay,
    )

    private data class Stack(
        val id: Int,
        val mode: Int,
        val activityType: Int,
        val bounds: Rect,
        val displayId: Int,
        val visible: Boolean,
        val taskIds: IntArray,
        val taskUsers: IntArray,
        val taskNames: Array<*>,
        val taskBounds: Array<*>,
        val topActivity: ComponentName?,
    ) {
        val topTaskId get() = taskIds.lastOrNull() ?: -1
        val topTaskUser get() = taskUsers.lastOrNull() ?: -1
        val topTaskBounds = taskBounds.lastOrNull() as? Rect
        val isDock: Boolean get() = topActivity == dockActivity || topActivity == paneDock || topActivity == picker
        val isHome: Boolean get() = activityType == ACTIVITY_TYPE_HOME
        val isToolbarRedirect: Boolean get() = topActivity.isToolbarRedirect()

        fun appTasks(): Sequence<Int> {
            if (mode != FULLSCREEN || activityType !in ACTIVITY_TYPE_UNDEFINED..ACTIVITY_TYPE_STANDARD) return emptySequence()
            return taskIds.indices.reversed().asSequence().mapNotNull { index ->
                val activity = if (index == taskIds.lastIndex) topActivity
                    else (taskNames.getOrNull(index) as? String)?.let(ComponentName::unflattenFromString)
                taskIds[index].takeIf {
                    taskUsers.getOrNull(index) == Endpoints.USER_ID && activity != null &&
                        activity != dockActivity && activity != paneDock && activity != picker && !activity.isToolbarRedirect()
                }
            }
        }

        fun contains(taskId: Int): Boolean = taskUsers.getOrNull(taskIds.indexOf(taskId)) == Endpoints.USER_ID

        fun rootActivity(taskId: Int?): ComponentName? =
            (taskNames.getOrNull(taskIds.indexOf(taskId ?: -1)) as? String)?.let(ComponentName::unflattenFromString)

        fun taskRect(taskId: Int): Rect = taskBounds.getOrNull(taskIds.indexOf(taskId)) as? Rect ?: bounds

        fun fitsBeside(other: Stack): Boolean = !bounds.isEmpty && !other.bounds.isEmpty &&
            !Rect.intersects(bounds, other.bounds) &&
            (topTaskBounds == null || bounds.contains(topTaskBounds)) &&
            (other.topTaskBounds == null || other.bounds.contains(other.topTaskBounds))

        fun shows(app: DockSplitApp): Boolean =
            if (app.taskId != null) topTaskId == app.taskId else topActivity?.packageName == app.packageName

        fun topTaskIdFor(app: DockSplitApp): Int = app.taskId ?: topTaskId

    }

    private companion object {
        const val TAG = "DockSplitScreen"
        const val FULLSCREEN = 1
        const val RESIZE_MODE_UNRESIZEABLE = 0
        const val PRIMARY = 3
        const val SECONDARY = 4
        const val FREEFORM = 5
        const val ACTIVITY_TYPE_UNDEFINED = 0
        const val ACTIVITY_TYPE_STANDARD = 1
        const val ACTIVITY_TYPE_HOME = 2
        const val PRIMARY_HANDOFF_MS = 2_000L
        const val PRIMARY_HANDOFF_POLL_MS = 100L
        const val DISPLAY_RELEASE_GRACE_MS = 1_500L
        val picker = ComponentName(Endpoints.APP_PACKAGE, Endpoints.SPLIT_DOCK_ACTIVITY)
        val dockActivity = ComponentName(Endpoints.APP_PACKAGE, Endpoints.DOCK_ACTIVITY)
        val paneDock = ComponentName(Endpoints.APP_PACKAGE, Endpoints.PANE_DOCK_ACTIVITY)
        val studentHomeDispatcher = ComponentName("com.iflytek.student.hd", "com.iflytek.elpmobile.student.ui.HDDispatcherActivity")

        fun ComponentName?.isToolbarRedirect(): Boolean = this != null && className.endsWith(".EmptyActivity") &&
            (packageName == "com.iflytek.globaltoolbar.student" || packageName == Endpoints.IFly_LOGIN_PACKAGE)
    }
}
