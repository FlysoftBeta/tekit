package app.tekit.daemon

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import app.tekit.protocol.DockFloatOpen
import app.tekit.protocol.DockFloatResize
import app.tekit.protocol.DockFloatingAppearance
import app.tekit.protocol.DockFloatingTask
import app.tekit.protocol.DockPanePosition
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.DockSplitPick
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.DockSplitStart
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.FloatingBounds
import app.tekit.protocol.FloatingDisplayTask
import app.tekit.protocol.FreeformAvailability
import app.tekit.protocol.FreeformSettings
import app.tekit.protocol.HydrationState
import app.tekit.protocol.LiveFloatOpen
import app.tekit.protocol.RpcException
import java.util.concurrent.ConcurrentHashMap

/** Android 9's task manager owns the split and divider. Dock temporarily occupies a task in it. */
internal class DockSplitScreen(private val runtime: DaemonRuntime, private val tasks: SystemTasks) {
    private val displayManager get() = runtime.system.getSystemService(DisplayManager::class.java)
    private val floating = ConcurrentHashMap<Int, FloatingApp>()
    private val freeformClips = mutableMapOf<Int, FreeformClip>()
    private val liveFloats = ConcurrentHashMap<IBinder, LiveFloat>()

    fun ownsFloating(taskId: Int): Boolean = floating.containsKey(taskId)

    fun usesFullSnapshot(taskId: Int): Boolean =
        ownsFloating(taskId) || liveFloats.values.any { it.taskId == taskId }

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
        val launchIntent = launcherIntent(target)
        if (liveFloats.values.any { active ->
                if (targetId != null) active.taskId == targetId else active.packageName == packageName
            }) reject("This task already has a floating window")
        when (source?.mode) {
            FREEFORM -> {
                val taskId = requireNotNull(targetId)
                if (!source.visible) {
                    am.moveTaskToFront(taskId, 0, null)
                    if (waitForStack(am) { it.id == source.id && it.contains(taskId) } == null) {
                        reject("Android could not bring the floating task forward")
                    }
                }
                leaveFreeform(am, taskId)
            }
            null, FULLSCREEN -> Unit
            else -> reject("Open the selected task in fullscreen first")
        }
        val manager = displayManager ?: reject("The display service is unavailable")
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
            runtime.session?.windowManager?.dontOverrideDisplayInfo(display.id)
            val launch = launchOptions(FULLSCREEN).setLaunchDisplayId(display.id)
            if (targetId != null) {
                val result = am.startActivityFromRecents(targetId, launch.toBundle())
                if (result < 0) reject("Android refused to open the selected task ($result)")
            } else {
                startActivity(am, requireNotNull(launchIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), launch.toBundle())
            }
            val opened = waitForStack(am, display.id) { it.topTaskUser == Endpoints.USER_ID && it.shows(target) }
                ?: reject("Android could not open the selected task on the floating display")
            opened.topTaskIdFor(target).also { active.taskId = it }
        } catch (failure: Exception) {
            runCatching { finishLiveFloat(owner) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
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
    fun finishLiveFloat(owner: IBinder, dismiss: Boolean = false) {
        val active = liveFloats[owner] ?: return
        val am = tasks.activityManager()
        for (stack in stacks(am, active.display.id)) {
            for (taskId in stack.taskIds.filter(stack::contains)) {
                if (dismiss && taskId == active.taskId) am.removeTask(taskId)
                else reparentToFullscreen(am, taskId)
            }
        }
        check(stacks(am, active.display.id).none { it.taskIds.isNotEmpty() }) {
            "Android did not empty the floating display"
        }
        liveFloats.remove(owner)
        runCatching { owner.unlinkToDeath(active.death, 0) }
        active.display.release()
    }

    @Synchronized
    fun liveTasks(): List<FloatingDisplayTask> = withManager { am ->
        val all = allStacks(am)
        liveFloats.values.mapNotNull { active ->
            val id = active.taskId ?: return@mapNotNull null
            val stack = all.firstOrNull { it.displayId == active.display.id && it.contains(id) }
                ?: return@mapNotNull null
            val bounds = stack.taskRect(id)
            FloatingDisplayTask(id, bounds.width(), bounds.height())
        }
    }

    fun forwardLiveTouch(owner: IBinder, event: MotionEvent) {
        liveFloats[owner]?.display?.forward(event)
    }

    fun freeformAvailability(): FreeformAvailability? = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
        runCatching { FreeformSettings.availability(runtime.settings::global) }.getOrNull()
    } else {
        FreeformAvailability.UNSUPPORTED
    }

    @Synchronized
    fun openFloating(params: DockFloatOpen): DockFloatingTask = withManager { am ->
        if (freeformAvailability() != FreeformAvailability.READY) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Floating windows are unavailable")
        }
        val bounds = checkedBounds(params.bounds)
        val app = resolveLaunchTarget(params.app)
        val intent = launcherIntent(app)
        val taskId = app.taskId
        val current = stacks(am)
        if (current.any { it.mode == PRIMARY }) reject("Close split screen before opening a floating window")
        val previous = current.firstOrNull {
            if (taskId != null) it.contains(taskId)
            else it.topTaskUser == Endpoints.USER_ID && it.shows(app)
        }
        val existingId = app.taskId ?: previous?.topTaskId
        val target = if (existingId != null && existingId >= 0) {
            DockSplitApp(app.packageName, existingId)
        } else {
            app
        }
        var openedId: Int? = null
        var previousEntry: FloatingApp? = null
        try {
            val opened = if (previous?.mode == FREEFORM) {
                am.moveTaskToFront(requireNotNull(existingId), 0, null)
                waitForStack(am) { it.mode == FREEFORM && it.topTaskUser == Endpoints.USER_ID && it.shows(target) }
                    ?: reject("Android did not bring the floating task forward")
            } else {
                launchFreeform(am, target, if (target.taskId == null) intent else null, bounds)
            }
            val id = opened.topTaskId
            if (opened.taskIds.size != 1) reject("Android reused a shared floating stack")
            openedId = id
            previousEntry = floating.put(id, FloatingApp(app.packageName))
            revealFloatingPeers(am, id)
            resizeFloating(am, id, bounds)
        } catch (failure: Exception) {
            openedId?.let { id ->
                val saved = previousEntry
                if (saved == null) floating.remove(id) else floating[id] = saved
            }
            updateFreeformClips(am)
            throw failure
        }
    }

    @Synchronized
    fun resizeFloating(params: DockFloatResize): DockFloatingTask = withManager { am ->
        val stack = requireFloating(am, params.taskId)
        if (stack.topTaskId != params.taskId) am.moveTaskToFront(params.taskId, 0, null)
        resizeFloating(am, params.taskId, checkedBounds(params.bounds))
    }

    /** Opening a Dock window brings its expanded peers above Home in their existing order. */
    private fun revealFloatingPeers(am: IActivityManager, selected: Int) {
        val hidden = stacks(am).asReversed().filter { stack ->
            val id = stack.topTaskId
            stack.mode == FREEFORM && stack.taskIds.size == 1 && !stack.visible &&
                id != selected && stack.contains(id) && floating[id]?.minimized == false
        }
        if (hidden.isNotEmpty()) {
            for (stack in hidden) {
                am.moveTaskToFront(stack.topTaskId, 0, null)
            }
            am.moveTaskToFront(selected, 0, null)
        }
    }

    @Synchronized
    fun currentFloating(taskId: Int): DockFloatingTask? = withManager { am ->
        floatingStack(am, taskId)?.result(taskId)
    }

    @Synchronized
    fun floatingAppearance(taskId: Int): DockFloatingAppearance? = withManager { am ->
        val initial = floatingStack(am, taskId) ?: return@withManager null
        val clip = freeformClips[initial.id]?.takeIf { it.taskId == taskId }
        val stack = if (clip != null && initial.bounds != clip.bounds) {
            stacks(am).firstOrNull { it.mode == FREEFORM && it.contains(taskId) } ?: return@withManager null
        } else initial
        val cropped = clip != null && stack.visible && stack.id == initial.id &&
            stack.taskIds.size == 1 && stack.bounds == clip.bounds && stack.topTaskBounds == clip.bounds
        DockFloatingAppearance(stack.result(taskId), cropped)
    }

    private fun floatingStack(am: IActivityManager, taskId: Int): Stack? {
        if (!ownsFloating(taskId)) return null
        val all = stacks(am)
        updateFreeformClips(am, all)
        return all.firstOrNull { it.mode == FREEFORM && it.contains(taskId) }
    }

    @Synchronized
    fun minimizeFloating(taskId: Int) = withManager { am ->
        val selected = requireFloating(am, taskId)
        val live = stacks(am).filter { it.mode == FREEFORM && it.visible }
        if (live.any { stack -> stack.taskIds.any { it != taskId } }) {
            reject("Android 9 cannot hide one of these floating tasks independently")
        }
        clearFreeformClip(am, selected.id)
        // Bringing Home forward hides the stack without invalidating queued freeform layout work.
        startActivity(am, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FULLSCREEN)
        if (!waitUntilHidden(am, taskId)) reject("The floating task is still visible")
        floating[taskId]?.let { floating[taskId] = it.copy(minimized = true) }
    }

    @Synchronized
    fun fullscreenFloating(taskId: Int): Unit = withManager { am ->
        leaveFreeform(am, taskId)
    }

    @Synchronized
    fun finishFloating() {
        for (owner in liveFloats.keys.toList()) {
            runCatching { finishLiveFloat(owner) }
                .onFailure { failure -> Log.w(TAG, "Could not return the always-on-top task to fullscreen", failure) }
        }
        if (freeformClips.isNotEmpty()) {
            runCatching {
                tasks.call("restore freeform stack bounds") {
                    val am = tasks.activityManager()
                    val all = stacks(am)
                    for (stackId in freeformClips.keys.toList()) {
                        runCatching { clearFreeformClip(am, stackId, all) }
                            .onFailure { Log.w(TAG, "Could not clear the crop for floating stack ${stackId}", it) }
                    }
                }
            }.onFailure { Log.w(TAG, "Could not clear the floating window crop", it) }
        }
        floating.clear()
    }

    private fun requireFloating(am: IActivityManager, taskId: Int): Stack {
        if (!ownsFloating(taskId)) reject("This task is not managed by Dock")
        return stacks(am).firstOrNull { it.mode == FREEFORM && it.contains(taskId) }
            ?: reject("The floating task is no longer available")
    }

    private fun resizeFloating(am: IActivityManager, taskId: Int, bounds: Rect): DockFloatingTask {
        val current = requireFloating(am, taskId)
        if (current.taskRect(taskId) == bounds) {
            updateFreeformClips(am)
            return current.result(taskId)
        }
        runtime.session?.windowManager?.asBinder()?.let(::requireNativeDragIdle)
        clearFreeformClip(am, current.id)
        am.resizeTask(taskId, bounds, RESIZE_USER)
        updateFreeformClips(am)
        return requireFloating(am, taskId).result(taskId)
    }

    private fun updateFreeformClips(am: IActivityManager, all: List<Stack> = stacks(am)) {
        val freeform = all.filter { it.mode == FREEFORM }
        freeformClips.keys.retainAll(freeform.map(Stack::id).toSet())
        val window = runtime.session?.windowManager?.asBinder()
        val dragIdle by lazy { window != null && PieFreeformExit.nativeDragIdle(window) }
        for (stack in freeform) {
            runCatching {
                val taskId = stack.taskIds.singleOrNull()
                val clip = freeformClips[stack.id]
                val bounds = stack.topTaskBounds
                if (taskId == null || !stack.visible || !ownsFloating(taskId) || !stack.contains(taskId) ||
                    (clip != null && clip.taskId != taskId) || bounds == null || bounds.isEmpty) {
                    clearFreeformClip(am, stack.id, all)
                    return@runCatching
                }
                if (stack.bounds == bounds) {
                    if (clip != null && clip.bounds != bounds) freeformClips[stack.id] = clip.copy(bounds = Rect(bounds))
                    return@runCatching
                }
                if (window == null || !dragIdle) {
                    clearFreeformClip(am, stack.id, all)
                    return@runCatching
                }
                if (clip == null && !PieFreeformExit.stackFillsParent(window, stack.displayId, stack.id)) return@runCatching
                // Keep explicit task bounds so Android can resize the task inside its cropped stack.
                freeformClips[stack.id] = FreeformClip(taskId, Rect(bounds))
                am.resizeStack(stack.id, bounds, false, true, false, 0)
            }.onFailure { Log.w(TAG, "Could not update the crop for floating stack ${stack.id}", it) }
        }
    }

    private fun clearFreeformClip(am: IActivityManager, stackId: Int, all: List<Stack>? = null) {
        if (stackId !in freeformClips) return
        if ((all ?: stacks(am)).any { it.id == stackId && it.mode == FREEFORM }) {
            am.resizeStack(stackId, null, false, true, false, 0)
        }
        freeformClips.remove(stackId)
    }

    private fun isolatedFreeform(am: IActivityManager, taskId: Int): Stack {
        val all = stacks(am)
        val selected = all.singleOrNull {
            it.mode == FREEFORM && it.visible && it.contains(taskId) && it.taskIds.size == 1
        }
        if (selected == null || all.any { it.mode == PRIMARY || it.mode == SECONDARY }) {
            throw RpcException(ErrorCode.UNAVAILABLE, "The selected window must be visible in its own floating stack")
        }
        return selected
    }

    private fun leaveFreeform(am: IActivityManager, taskId: Int) {
        val window = runtime.session?.windowManager?.asBinder()
            ?: throw RpcException(ErrorCode.IO_ERROR, "WindowManager is unavailable")
        requireNativeDragIdle(window)
        val opening = isolatedFreeform(am, taskId)
        val display = displayManager ?: throw RpcException(ErrorCode.UNAVAILABLE, "DisplayManager is unavailable")
        val originalBounds = Rect(opening.taskRect(taskId))
        var restoreBounds: Rect? = null
        try {
            clearFreeformClip(am, opening.id)
            val inheritedBounds = PieFreeformExit.fillsParent(window, opening.displayId, opening.id, taskId)
            check(inheritedBounds || !originalBounds.isEmpty) { "The floating task has no bounds to restore" }
            PieFreeformExit.quiesce(display, clearBounds = {
                check(isolatedFreeform(am, taskId).id == opening.id) { "The floating task moved to another stack" }
                requireNativeDragIdle(window)
                if (!inheritedBounds) restoreBounds = originalBounds
                // A non-null empty Rect keeps the task freeform while clearing its override bounds.
                am.resizeTask(taskId, Rect(), RESIZE_SYSTEM)
            }, ready = {
                check(isolatedFreeform(am, taskId).id == opening.id) { "The floating task moved to another stack" }
                requireNativeDragIdle(window)
                PieFreeformExit.fillsParent(window, opening.displayId, opening.id, taskId)
            })
        } catch (failure: Exception) {
            Log.w(TAG, "Could not prepare freeform task $taskId for a mode change", failure)
            restoreFreeformBounds(am, window, opening.id, taskId, restoreBounds)
            updateFreeformClips(am)
            val error = failure as? RpcException
                ?: RpcException(ErrorCode.UNAVAILABLE, "Could not prepare the floating window for a mode change", failure)
            if (error.code == ErrorCode.UNAVAILABLE) requireNativeDragIdle(window)
            throw error
        }
        try {
            reparentToFullscreen(am, taskId)
        } catch (failure: Exception) {
            restoreFreeformBounds(am, window, opening.id, taskId, restoreBounds)
            updateFreeformClips(am)
            throw failure
        }
    }

    private fun requireNativeDragIdle(window: IBinder) {
        val idle = try {
            PieFreeformExit.nativeDragIdle(window)
        } catch (failure: Exception) {
            throw RpcException(ErrorCode.IO_ERROR, "Could not check whether Android is dragging a window", failure)
        }
        if (!idle) reject("Finish the native window drag before changing modes")
    }

    private fun restoreFreeformBounds(am: IActivityManager, window: IBinder, stackId: Int, taskId: Int, bounds: Rect?) {
        if (bounds == null) return
        runCatching {
            if (stacks(am).any { it.id == stackId && it.mode == FREEFORM && it.contains(taskId) }) {
                requireNativeDragIdle(window)
                am.resizeTask(taskId, bounds, RESIZE_SYSTEM)
            }
        }.onFailure { Log.w(TAG, "Could not restore bounds of freeform task $taskId", it) }
    }

    private fun reparentToFullscreen(am: IActivityManager, taskId: Int) {
        val launch = launchOptions(FULLSCREEN).setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        val result = am.startActivityFromRecents(taskId, launch.toBundle())
        if (result < 0 || waitForStack(am) { it.mode == FULLSCREEN && it.topTaskId == taskId } == null) {
            reject("Android did not move the selected window to fullscreen")
        }
        floating.remove(taskId)
    }

    private fun checkedBounds(bounds: FloatingBounds): Rect {
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: reject("The display is unavailable")
        @Suppress("DEPRECATION")
        val size = Point().also(display::getRealSize)
        if (bounds.left !in 0 until bounds.right || bounds.top !in 0 until bounds.bottom ||
            bounds.right > size.x || bounds.bottom > size.y) reject("The floating bounds are outside the display")
        return Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    @Synchronized
    fun start(params: DockSplitStart) = withManager { am ->
        val current = stacks(am)
        if (current.any { it.mode == PRIMARY }) reject("A split screen is already open")
        val app = resolveLaunchTarget(params.app)
        val fromFreeform = current.firstOrNull { it.mode == FREEFORM && it.shows(app) }
        if (fromFreeform == null) {
            requireNoFloatingTasks(current)
            launch(am, app, launcherIntent(app), FULLSCREEN)
        }
        val first = fromFreeform ?: waitForStack(am) { it.mode == FULLSCREEN && it.shows(app) }
            ?: reject("The first app did not open")
        val firstTaskId = first.topTaskIdFor(app)
        val resizeable = am.getRecentTasks(32, 0, Endpoints.USER_ID)?.list.orEmpty()
            .filterIsInstance<ActivityManager.RecentTaskInfo>()
            .firstOrNull { it.persistentId == firstTaskId }
            ?.let { it.javaClass.getField("supportsSplitScreenMultiWindow").getBoolean(it) }
        if (resizeable == false) reject("The first app does not support split screen")
        val createMode = if (params.side == DockSplitSide.START) 0 else 1
        if (fromFreeform == null) {
            startSplit(am, firstTaskId, createMode)
        } else {
            if (current.any { stack -> stack.mode == FREEFORM && stack.taskIds.any { it != firstTaskId } }) {
                reject("Close other floating windows before starting split screen")
            }
            leaveFreeform(am, firstTaskId)
            startSplit(am, firstTaskId, createMode)
        }
    }

    private fun startSplit(am: IActivityManager, taskId: Int, createMode: Int) {
        val current = stacks(am)
        requireNoFloatingTasks(current)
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
        requireNoFloatingTasks(stacks)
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
        return if (recent != null || floating[id]?.packageName == app.packageName) app else app.copy(taskId = null)
    }

    private fun launch(am: IActivityManager, app: DockSplitApp, intent: Intent?, mode: Int, bounds: Rect? = null) {
        if (intent != null) {
            startActivity(am, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), mode, bounds)
        } else {
            val taskId = requireNotNull(app.taskId)
            val result = am.startActivityFromRecents(taskId, if (mode == FULLSCREEN) null else options(mode, bounds))
            if (result < 0) reject("Android refused to open the selected task ($result)")
        }
    }

    private fun launchFreeform(am: IActivityManager, app: DockSplitApp, intent: Intent?, bounds: Rect): Stack {
        launch(am, app, intent, FREEFORM, bounds)
        fun find() = waitForStack(am) { it.mode == FREEFORM && it.topTaskUser == Endpoints.USER_ID && it.shows(app) }
        find()?.let { return it }
        reject("Android did not open the selected task in a floating window")
    }

    private fun openDock(am: IActivityManager, className: String, mode: Int) {
        val intent = Intent().setComponent(ComponentName(Endpoints.APP_PACKAGE, className))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra(Endpoints.EXTRA_DOCK_PANE_ROUTED, true)
        startActivity(am, intent, mode)
    }

    private fun startActivity(am: IActivityManager, intent: Intent, mode: Int, bounds: Rect? = null) {
        startActivity(am, intent, options(mode, bounds))
    }

    private fun startActivity(am: IActivityManager, intent: Intent, options: Bundle) {
        val start = IActivityManager::class.java.methods.single {
            it.name == "startActivityAsUser" && it.parameterTypes.size == 11
        }
        val result = start.invoke(am, null, "android", intent, null, null, null, 0, 0, null,
            options, Endpoints.USER_ID) as Int
        if (result < 0) reject("Android refused to open the activity ($result)")
    }

    private fun options(mode: Int, bounds: Rect?): Bundle = launchOptions(mode, bounds).toBundle()

    private fun launchOptions(mode: Int, bounds: Rect? = null): ActivityOptions {
        val options = ActivityOptions.makeBasic()
        if (bounds != null) options.setLaunchBounds(bounds)
        ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
            .invoke(options, mode)
        return options
    }

    private fun requireNoFloatingTasks(stacks: List<Stack>) {
        // A launcher intent can reuse a hidden native task even when Dock has no entry for it.
        if (stacks.any { it.mode == FREEFORM && it.taskIds.isNotEmpty() }) {
            throw RpcException(ErrorCode.UNAVAILABLE, "Close floating windows before choosing split-screen apps")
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
        val taskIds = type.getField("taskIds").get(info) as IntArray
        val taskUsers = type.getField("taskUserIds").get(info) as? IntArray
        val taskBounds = type.getField("taskBounds").get(info) as? Array<*>
        return Stack(
            id = type.getField("stackId").getInt(info),
            mode = mode,
            bounds = type.getField("bounds").get(info) as Rect,
            displayId = type.getField("displayId").getInt(info),
            visible = type.getField("visible").getBoolean(info),
            taskIds = taskIds,
            taskUsers = taskUsers ?: IntArray(0),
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

    private fun waitUntilHidden(am: IActivityManager, taskId: Int): Boolean {
        val deadline = SystemClock.uptimeMillis() + 500L
        do {
            if (stacks(am).none { it.topTaskId == taskId && it.visible }) return true
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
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

    private data class FloatingApp(val packageName: String, val minimized: Boolean = false)

    private data class LiveFloat(
        val death: IBinder.DeathRecipient,
        val packageName: String,
        @Volatile var taskId: Int?,
        val display: LiveFloatingDisplay,
    )

    private data class FreeformClip(val taskId: Int, val bounds: Rect)

    private data class Stack(
        val id: Int,
        val mode: Int,
        val bounds: Rect,
        val displayId: Int,
        val visible: Boolean,
        val taskIds: IntArray,
        val taskUsers: IntArray,
        val taskBounds: Array<*>,
        val topActivity: ComponentName?,
    ) {
        val topTaskId get() = taskIds.lastOrNull() ?: -1
        val topTaskUser get() = taskUsers.lastOrNull() ?: -1
        val topTaskBounds = taskBounds.lastOrNull() as? Rect
        val isDock: Boolean get() = topActivity == dockActivity || topActivity == paneDock || topActivity == picker

        fun contains(taskId: Int): Boolean = taskUsers.getOrNull(taskIds.indexOf(taskId)) == Endpoints.USER_ID

        fun taskRect(taskId: Int): Rect = taskBounds.getOrNull(taskIds.indexOf(taskId)) as? Rect ?: bounds

        fun fitsBeside(other: Stack): Boolean = !bounds.isEmpty && !other.bounds.isEmpty &&
            !Rect.intersects(bounds, other.bounds) &&
            (topTaskBounds == null || bounds.contains(topTaskBounds)) &&
            (other.topTaskBounds == null || other.bounds.contains(other.topTaskBounds))

        fun shows(app: DockSplitApp): Boolean =
            if (app.taskId != null) topTaskId == app.taskId else topActivity?.packageName == app.packageName

        fun topTaskIdFor(app: DockSplitApp): Int = app.taskId ?: topTaskId

        fun result(taskId: Int): DockFloatingTask {
            val rect = taskRect(taskId)
            return DockFloatingTask(taskId, FloatingBounds(rect.left, rect.top, rect.right, rect.bottom), visible)
        }
    }

    private companion object {
        const val TAG = "DockSplitScreen"
        const val FULLSCREEN = 1
        const val PRIMARY = 3
        const val SECONDARY = 4
        const val FREEFORM = 5
        const val RESIZE_SYSTEM = 0
        const val RESIZE_USER = 1
        val picker = ComponentName(Endpoints.APP_PACKAGE, Endpoints.SPLIT_DOCK_ACTIVITY)
        val dockActivity = ComponentName(Endpoints.APP_PACKAGE, Endpoints.DOCK_ACTIVITY)
        val paneDock = ComponentName(Endpoints.APP_PACKAGE, Endpoints.PANE_DOCK_ACTIVITY)
    }
}
