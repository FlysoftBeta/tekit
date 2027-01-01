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
import android.os.SystemClock
import android.view.Display
import app.tekit.protocol.DockFloatOpen
import app.tekit.protocol.DockFloatResize
import app.tekit.protocol.DockFloatingTask
import app.tekit.protocol.DockPanePosition
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.DockSplitPick
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.DockSplitStart
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.FloatingBounds
import app.tekit.protocol.FreeformAvailability
import app.tekit.protocol.FreeformSettings
import app.tekit.protocol.HydrationState
import app.tekit.protocol.RpcException

/** Android 9's task manager owns the split and divider. Dock temporarily occupies a task in it. */
internal class DockSplitScreen(private val runtime: DaemonRuntime, private val tasks: SystemTasks) {
    private val floating = mutableMapOf<Int, String>()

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
        val intent = launcherIntent(params.app)
        val previous = stacks(am).firstOrNull { it.topTaskUser == Endpoints.USER_ID && it.shows(params.app) }
        val existingId = params.app.taskId ?: previous?.topTaskId
        val target = if (existingId != null && existingId >= 0) {
            DockSplitApp(params.app.packageName, existingId)
        } else {
            params.app
        }
        try {
            if (previous != null && previous.mode != FREEFORM) {
                am.setTaskWindowingMode(previous.topTaskId, FREEFORM, true)
            }
            launch(am, target, if (target.taskId == null) intent else null, FREEFORM, bounds)
            val opened = waitForStack(am) { it.mode == FREEFORM && it.topTaskUser == Endpoints.USER_ID && it.shows(target) }
                ?: reject("Android did not open the selected task in a floating window")
            floating[opened.topTaskId] = params.app.packageName
            resizeFloating(am, opened.topTaskId, bounds)
        } catch (failure: Exception) {
            val opened = stacks(am).firstOrNull { it.mode == FREEFORM && it.topTaskUser == Endpoints.USER_ID && it.shows(target) }
            if (opened != null && previous?.mode != FREEFORM) {
                try {
                    am.setTaskWindowingMode(opened.topTaskId, FULLSCREEN, true)
                    floating.remove(opened.topTaskId)
                } catch (cleanupFailure: Exception) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
            throw failure
        }
    }

    @Synchronized
    fun resizeFloating(params: DockFloatResize): DockFloatingTask = withManager { am ->
        resizeFloating(am, params.taskId, checkedBounds(params.bounds))
    }

    @Synchronized
    fun currentFloating(taskId: Int): DockFloatingTask? = withManager { am ->
        val packageName = floating[taskId] ?: return@withManager null
        stacks(am).firstOrNull { it.mode == FREEFORM && it.topTaskId == taskId &&
            it.topActivity?.packageName == packageName }?.result()
    }

    @Synchronized
    fun minimizeFloating(taskId: Int) = withManager { am ->
        val previous = requireFloating(am, taskId)
        try {
            am.setTaskWindowingMode(taskId, FULLSCREEN, false)
            if (!waitUntilHidden(am, taskId)) {
                startActivity(am, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FULLSCREEN)
            }
            if (!waitUntilHidden(am, taskId)) {
                reject("The minimized task is still visible")
            }
        } catch (failure: Exception) {
            try {
                am.setTaskWindowingMode(taskId, FREEFORM, true)
                am.resizeTask(taskId, previous.topTaskBounds ?: previous.bounds, RESIZE_USER)
            } catch (restore: Exception) {
                failure.addSuppressed(restore)
            }
            throw failure
        }
    }

    @Synchronized
    fun fullscreenFloating(taskId: Int) = withManager { am ->
        requireFloating(am, taskId)
        am.setTaskWindowingMode(taskId, FULLSCREEN, true)
        if (waitForStack(am) { it.mode == FULLSCREEN && it.topTaskId == taskId } == null) {
            reject("Android did not return the task to full screen")
        }
        floating.remove(taskId)
        Unit
    }

    @Synchronized
    fun finishFloating() {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P || floating.isEmpty()) return
        tasks.call("return floating Dock tasks to fullscreen") {
            val am = tasks.activityManager()
            val registered = floating.toMap()
            for (stack in stacks(am)) {
                if (stack.mode == FREEFORM && registered[stack.topTaskId] == stack.topActivity?.packageName &&
                    stack.topTaskId in registered
                ) {
                    am.setTaskWindowingMode(stack.topTaskId, FULLSCREEN, false)
                    floating.remove(stack.topTaskId)
                }
            }
            floating.clear()
        }
    }

    private fun requireFloating(am: IActivityManager, taskId: Int): Stack {
        val packageName = floating[taskId] ?: reject("This task is not managed by Dock")
        return stacks(am).firstOrNull { it.mode == FREEFORM && it.topTaskId == taskId &&
            it.topActivity?.packageName == packageName } ?: reject("The floating task is no longer available")
    }

    private fun resizeFloating(am: IActivityManager, taskId: Int, bounds: Rect): DockFloatingTask {
        requireFloating(am, taskId)
        am.resizeTask(taskId, bounds, RESIZE_USER)
        return requireFloating(am, taskId).result()
    }

    private fun checkedBounds(bounds: FloatingBounds): Rect {
        val size = Point()
        val display = runtime.system.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: reject("The display is unavailable")
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        if (bounds.left !in 0 until bounds.right || bounds.top !in 0 until bounds.bottom ||
            bounds.right > size.x || bounds.bottom > size.y) reject("The floating bounds are outside the display")
        return Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    @Synchronized
    fun start(params: DockSplitStart) = withManager { am ->
        if (panes(am).any { it.mode == PRIMARY }) reject("A split screen is already open")
        val intent = launcherIntent(params.app)
        val fromFreeform = params.app.taskId?.let { id ->
            stacks(am).firstOrNull { it.mode == FREEFORM && it.topTaskId == id && floating[id] == params.app.packageName }
        }
        if (fromFreeform == null) launch(am, params.app, intent, FULLSCREEN)
        val first = fromFreeform ?: waitForStack(am) { it.mode == FULLSCREEN && it.shows(params.app) }
            ?: reject("The first app did not open")
        val resizeable = am.getRecentTasks(32, 0, Endpoints.USER_ID)?.list.orEmpty()
            .filterIsInstance<ActivityManager.RecentTaskInfo>()
            .firstOrNull { it.persistentId == first.topTaskId }
            ?.let { it.javaClass.getField("supportsSplitScreenMultiWindow").getBoolean(it) }
        if (resizeable == false) reject("The first app does not support split screen")
        val createMode = if (params.side == DockSplitSide.START) 0 else 1
        try {
            if (!am.setTaskWindowingModeSplitScreenPrimary(first.topTaskId, createMode, true, true, null, false)) {
                reject("Android could not start split screen")
            }
            openDock(am, Endpoints.SPLIT_DOCK_ACTIVITY, SECONDARY)
            val opened = waitForStack(am) { it.mode == SECONDARY && it.topActivity == picker }
                ?: reject("Dock did not open in the second pane")
            fitPane(am, opened)
            if (panes(am).none { it.mode == PRIMARY && it.topTaskId == first.topTaskId }) {
                reject("The first app left split screen")
            }
            floating.remove(first.topTaskId)
        } catch (failure: Exception) {
            try {
                if (panes(am).any { it.mode == PRIMARY && it.topTaskId == first.topTaskId }) {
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
        val panes = panes(am)
        val dock = panes.firstOrNull { it.topTaskId == params.dockTaskId && it.isDock }
            ?: reject("Dock's pane is no longer open")
        val primaryBefore = panes.firstOrNull { it.mode == PRIMARY && it.visible }
            ?: reject("The primary pane is no longer open")
        if (panes.any { it.mode != dock.mode && it.visible && it.topActivity?.packageName == params.app.packageName }) {
            reject("That app is already open in the other pane")
        }
        val intent = launcherIntent(params.app)
        launch(am, params.app, intent, dock.mode)
        val opened = waitForStack(am) { it.mode == dock.mode && it.shows(params.app) }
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
        if (app.taskId != null) {
            val task = tasks.recentTasks().tasks.firstOrNull { it.taskId == app.taskId }
            if (task?.packageName == app.packageName) return null
            reject("The selected task is no longer available")
        }
        val packages = runtime.packages ?: throw RpcException(ErrorCode.UNAVAILABLE, "The App is not attached")
        return packages.launcherIntentOnPie(app.packageName)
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

    private fun openDock(am: IActivityManager, className: String, mode: Int) {
        val intent = Intent().setComponent(ComponentName(Endpoints.APP_PACKAGE, className))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            .putExtra(Endpoints.EXTRA_DOCK_PANE_ROUTED, true)
        startActivity(am, intent, mode)
    }

    private fun startActivity(am: IActivityManager, intent: Intent, mode: Int, bounds: Rect? = null) {
        val start = IActivityManager::class.java.methods.single {
            it.name == "startActivityAsUser" && it.parameterTypes.size == 11
        }
        val result = start.invoke(am, null, "android", intent, null, null, null, 0, 0, null,
            options(mode, bounds), Endpoints.USER_ID) as Int
        if (result < 0) reject("Android refused to open the activity ($result)")
    }

    private fun options(mode: Int, bounds: Rect?): Bundle {
        val options = ActivityOptions.makeBasic()
        if (bounds != null) options.setLaunchBounds(bounds)
        ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
            .invoke(options, mode)
        return options.toBundle()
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

    private fun stacks(am: IActivityManager): List<Stack> {
        val stacks = invoke(am, "getAllStackInfos") as? List<*> ?: return emptyList()
        return stacks.filterNotNull().map(::stackInfo).filter { it.displayId == 0 }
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
            mode = mode,
            bounds = type.getField("bounds").get(info) as Rect,
            displayId = type.getField("displayId").getInt(info),
            visible = type.getField("visible").getBoolean(info),
            topTaskId = taskIds.lastOrNull() ?: -1,
            topTaskUser = taskUsers?.lastOrNull() ?: -1,
            topTaskBounds = taskBounds?.lastOrNull() as? Rect,
            topActivity = type.getField("topActivity").get(info) as? ComponentName,
        )
    }

    private fun waitForStack(am: IActivityManager, matches: (Stack) -> Boolean): Stack? {
        val deadline = SystemClock.uptimeMillis() + 1500L
        do {
            stacks(am).firstOrNull { it.visible && matches(it) }?.let { return it }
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

    private data class Stack(
        val mode: Int,
        val bounds: Rect,
        val displayId: Int,
        val visible: Boolean,
        val topTaskId: Int,
        val topTaskUser: Int,
        val topTaskBounds: Rect?,
        val topActivity: ComponentName?,
    ) {
        val isDock: Boolean get() = topActivity == dockActivity || topActivity == paneDock || topActivity == picker

        fun fitsBeside(other: Stack): Boolean = !bounds.isEmpty && !other.bounds.isEmpty &&
            !Rect.intersects(bounds, other.bounds) &&
            (topTaskBounds == null || bounds.contains(topTaskBounds)) &&
            (other.topTaskBounds == null || other.bounds.contains(other.topTaskBounds))

        fun shows(app: DockSplitApp): Boolean =
            if (app.taskId != null) topTaskId == app.taskId else topActivity?.packageName == app.packageName

        fun result(): DockFloatingTask {
            val rect = topTaskBounds ?: bounds
            return DockFloatingTask(topTaskId, FloatingBounds(rect.left, rect.top, rect.right, rect.bottom), visible)
        }
    }

    private companion object {
        const val FULLSCREEN = 1
        const val PRIMARY = 3
        const val SECONDARY = 4
        const val FREEFORM = 5
        const val RESIZE_USER = 1
        val picker = ComponentName(Endpoints.APP_PACKAGE, Endpoints.SPLIT_DOCK_ACTIVITY)
        val dockActivity = ComponentName(Endpoints.APP_PACKAGE, Endpoints.DOCK_ACTIVITY)
        val paneDock = ComponentName(Endpoints.APP_PACKAGE, Endpoints.PANE_DOCK_ACTIVITY)
    }
}
