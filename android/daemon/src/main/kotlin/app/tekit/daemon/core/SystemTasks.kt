package app.tekit.daemon.core

import android.app.ActivityManager
import android.app.IActivityManager
import android.app.IActivityTaskManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.ServiceManager
import android.os.SystemClock
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RecentTask
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.FileNotFoundException

/**
 * The system recents list, read and driven the way SystemUI does it. Android 9 keeps the task
 * methods in `IActivityManager`; Android 10 moved them to `IActivityTaskManager`. Both check the
 * caller's UID only, and uid 1000 holds REAL_GET_TASKS, START_TASKS_FROM_RECENTS and REMOVE_TASKS.
 */
internal object SystemTasks {
    fun recent(): List<RecentTask> {
        val slice = call("read the recent tasks") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                taskManager().getRecentTasks(MAX_TASKS, RECENT_IGNORE_UNAVAILABLE, Endpoints.USER_ID)
            } else {
                activityManager().getRecentTasks(MAX_TASKS, RECENT_IGNORE_UNAVAILABLE, Endpoints.USER_ID)
            }
        } ?: return emptyList()
        // lastActiveTime is SystemClock.elapsedRealtime() based; the wire carries wall-clock time.
        val wallOffset = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return slice.list.mapNotNull { info -> toRecentTask(info as ActivityManager.RecentTaskInfo, wallOffset) }
    }

    fun start(taskId: Int) {
        val result = call("start task $taskId") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                taskManager().startActivityFromRecents(taskId, null)
            } else {
                activityManager().startActivityFromRecents(taskId, null)
            }
        }
        // ActivityManager.START_* codes: negative values are failures.
        if (result < 0) {
            throw RpcException(ErrorCode.INTERNAL, "the system refused to start task $taskId ($result)")
        }
    }

    /**
     * Idempotent: a task that is already gone counts as removed. Android 9 answers false for it,
     * later releases answer true, so the result carries no information worth reporting.
     */
    fun remove(taskId: Int) {
        call("remove task $taskId") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                taskManager().removeTask(taskId)
            } else {
                activityManager().removeTask(taskId)
            }
        }
    }

    /**
     * Opens the reduced snapshot the system's TaskSnapshotPersister wrote when the task last left
     * the screen (`/data/system_ce/<user>/snapshots/<id>_reduced.jpg`, owned by system). Reading
     * the file avoids the GraphicBuffer that `getTaskSnapshot` returns, which this process cannot
     * read back without a GPU context.
     */
    fun openSnapshot(taskId: Int): ParcelFileDescriptor {
        val file = File(SNAPSHOT_DIRECTORY, "${taskId}_reduced.jpg")
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (failure: FileNotFoundException) {
            throw RpcException(ErrorCode.NOT_FOUND, "task $taskId has no snapshot", failure)
        }
    }

    @Suppress("DEPRECATION")
    private fun toRecentTask(info: ActivityManager.RecentTaskInfo, wallOffset: Long): RecentTask? {
        if (intField(info, "userId") != Endpoints.USER_ID) return null
        val base = info.baseActivity ?: info.baseIntent.component
        val packageName = base?.packageName ?: info.baseIntent.`package` ?: return null
        val taskId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.taskId else info.persistentId
        val running = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isRunning else info.id != -1
        val description = info.taskDescription
        return RecentTask(
            taskId = taskId,
            packageName = packageName,
            baseActivity = base?.flattenToString(),
            topActivity = info.topActivity?.flattenToString(),
            label = description?.label?.takeIf { it.isNotBlank() },
            lastActiveAt = longField(info, "lastActiveTime") + wallOffset,
            running = running,
        )
    }

    /** `userId` and `lastActiveTime` are hidden fields of RecentTaskInfo (Android 9) or TaskInfo. */
    private fun intField(info: Any, name: String): Int = hiddenField(info, name) as Int

    private fun longField(info: Any, name: String): Long = hiddenField(info, name) as Long

    private fun hiddenField(info: Any, name: String): Any = try {
        info.javaClass.getField(name).get(info)
            ?: throw RpcException(ErrorCode.INTERNAL, "RecentTaskInfo.$name is null")
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(ErrorCode.INTERNAL, "RecentTaskInfo.$name is unavailable: ${failure.describe()}", failure)
    }

    /** A dead system service is UNAVAILABLE; a refused call PERMISSION_DENIED; an unknown task NOT_FOUND. */
    private inline fun <T> call(what: String, block: () -> T): T = try {
        block()
    } catch (failure: RemoteException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "could not $what: ${failure.describe()}", failure)
    } catch (failure: SecurityException) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, "could not $what: ${failure.describe()}", failure)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.NOT_FOUND, "could not $what: ${failure.describe()}", failure)
    }

    private fun activityManager(): IActivityManager =
        IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the activity manager is unavailable")

    private fun taskManager(): IActivityTaskManager =
        IActivityTaskManager.Stub.asInterface(ServiceManager.getService("activity_task"))
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the activity task manager is unavailable")

    private const val MAX_TASKS = 32

    private val SNAPSHOT_DIRECTORY = File("/data/system_ce/${Endpoints.USER_ID}/snapshots")

    /** ActivityManager.RECENT_IGNORE_UNAVAILABLE: skip tasks whose app is gone. */
    private const val RECENT_IGNORE_UNAVAILABLE = 0x0002
}
