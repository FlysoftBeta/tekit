package app.tekit.daemon

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import app.tekit.protocol.DockPanePosition
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.DockSplitPick
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.DockSplitStart
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.HydrationState
import app.tekit.protocol.RpcException

/** Android 9's task manager owns the split and divider. Dock temporarily occupies a task in it. */
internal class DockSplitScreen(private val runtime: DaemonRuntime, private val tasks: SystemTasks) {
    @Synchronized
    fun start(params: DockSplitStart) = withManager { am ->
        if (panes(am).any { it.mode == PRIMARY }) reject("A split screen is already open")
        val intent = launcherIntent(params.app)
        launch(am, params.app, intent, FULLSCREEN)
        val first = waitForStack(am) { it.mode == FULLSCREEN && it.shows(params.app) }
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

    private fun launch(am: IActivityManager, app: DockSplitApp, intent: Intent?, mode: Int) {
        if (intent != null) {
            startActivity(am, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), mode)
        } else {
            val taskId = requireNotNull(app.taskId)
            val result = am.startActivityFromRecents(taskId, if (mode == FULLSCREEN) null else options(mode))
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
        val start = IActivityManager::class.java.methods.single {
            it.name == "startActivityAsUser" && it.parameterTypes.size == 11
        }
        val result = start.invoke(am, null, "android", intent, null, null, null, 0, 0, null,
            options(mode), Endpoints.USER_ID) as Int
        if (result < 0) reject("Android refused to open the activity ($result)")
    }

    private fun options(mode: Int): Bundle {
        val options = ActivityOptions.makeBasic()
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
        val taskBounds = type.getField("taskBounds").get(info) as? Array<*>
        return Stack(
            mode = mode,
            bounds = type.getField("bounds").get(info) as Rect,
            displayId = type.getField("displayId").getInt(info),
            visible = type.getField("visible").getBoolean(info),
            topTaskId = taskIds.lastOrNull() ?: -1,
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
    }

    private companion object {
        const val FULLSCREEN = 1
        const val PRIMARY = 3
        const val SECONDARY = 4
        val picker = ComponentName(Endpoints.APP_PACKAGE, Endpoints.SPLIT_DOCK_ACTIVITY)
        val dockActivity = ComponentName(Endpoints.APP_PACKAGE, Endpoints.DOCK_ACTIVITY)
        val paneDock = ComponentName(Endpoints.APP_PACKAGE, Endpoints.PANE_DOCK_ACTIVITY)
    }
}
