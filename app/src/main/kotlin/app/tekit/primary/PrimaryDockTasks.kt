package app.tekit.primary

import android.os.ParcelFileDescriptor
import app.tekit.ipc.DaemonClient
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RecentTask
import app.tekit.protocol.TaskParams

/** The Dock's task operations on one ready Primary attachment. */
internal class PrimaryDockTasks(
    val generation: Long,
    private val rpc: DaemonClient,
    private val snapshotClient: DaemonClient,
) {
    suspend fun recentTasks(): List<RecentTask> = rpc.call(Methods.TasksRecent, Unit).tasks

    suspend fun foregroundSwitches(since: Long, ignoredActivities: List<String>): ForegroundSwitches =
        rpc.call(Methods.UsageForeground, ForegroundSwitchesParams(since, ignoredActivities))

    suspend fun startTask(taskId: Int) = rpc.call(Methods.TasksStart, TaskParams(taskId))

    suspend fun removeTask(taskId: Int) = rpc.call(Methods.TasksRemove, TaskParams(taskId))

    fun openTaskSnapshot(taskId: Int): ParcelFileDescriptor? =
        snapshotClient.openTaskSnapshot(taskId, generation)
}
