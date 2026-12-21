package app.tekit.daemon

import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods

/**
 * The recents and usage surface Primary drives: read the system recents list, start or remove one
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
        on(Methods.TasksRemove) { params -> runtime.tasks.removeTask(params.taskId) }
        on(Methods.UsageForeground) { params ->
            val primary = runtime.requirePrimaryBinding().session
            ForegroundUsage.switches(primary.usageStatsManager, params, primary.userId)
        }
    }
}
