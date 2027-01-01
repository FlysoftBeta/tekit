package app.tekit.daemon

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * The recents and usage surface the App drives: read the system recents list, start or remove one
 * task, and read the foreground switches of a time window.
 *
 * [SystemTasks] and [ForegroundUsage] own the system calls; this class only binds them to the wire
 * methods. A snapshot travels through `IDaemonService.openTaskSnapshot` instead, because a screen
 * is too large for a JSON reply.
 */
internal class TaskHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.TasksRecent) { runtime.tasks.recentTasks() }
        on(Methods.TasksStart) { params -> runtime.tasks.startTask(params.taskId) }
        on(Methods.DockSplitStart) { params -> runtime.tasks.dockSplit.start(params) }
        on(Methods.DockSplitPick) { params -> runtime.tasks.dockSplit.pick(params) }
        on(Methods.DockSplitCancel) { params -> runtime.tasks.dockSplit.cancel(params.taskId) }
        on(Methods.DockFollowFocus) { params -> runtime.tasks.dockSplit.followFocus(params) }
        on(Methods.DockFloatAvailability) { runtime.tasks.dockSplit.floatingAvailability() }
        on(Methods.DockFloatLaunchLayout) { runtime.tasks.dockSplit.launchLayout(it) }
        on(Methods.DockDisplayTasks) { runtime.tasks.dockSplit.liveTasks() }
        on(Methods.TasksRemove) { params -> runtime.tasks.removeTask(params.taskId) }
        on(Methods.UsageForeground) { params ->
            val manager = runtime.session?.usageStatsManager
                ?: throw RpcException(
                    ErrorCode.UNAVAILABLE,
                    "the App is not attached; usage stats are unavailable",
                )
            ForegroundUsage.switches(manager, params)
        }
    }
}
