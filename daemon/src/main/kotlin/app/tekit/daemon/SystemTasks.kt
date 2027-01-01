package app.tekit.daemon

import android.app.ActivityManager
import android.app.IActivityManager
import android.app.IActivityTaskManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.ServiceManager
import android.os.SystemClock
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RecentTask
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.IOException
import java.lang.reflect.InvocationTargetException

/**
 * The system recents list and its snapshots, driven the way SystemUI does it.
 *
 * Android 9 keeps the task methods in `IActivityManager`; Android 10 moved them to
 * `IActivityTaskManager`. Both check the caller's UID only, and uid 1000 holds REAL_GET_TASKS,
 * START_TASKS_FROM_RECENTS and REMOVE_TASKS.
 *
 * The package check goes through the App-supplied [app.tekit.daemon.system.Packages] binder: this
 * process cannot look up the `package` service itself. A package service that is unavailable keeps
 * the task, because a stale recents row is better than dropping a live one.
 */
internal class SystemTasks(private val runtime: DaemonRuntime) {
    val dockSplit = DockSplitScreen(runtime, this)

    /** The top activities of visible stacks, including secondary displays and split panes. */
    internal fun visibleTopPackages(): Set<String> = call("read visible tasks") {
        val (managerType, manager) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            IActivityTaskManager::class.java to taskManager()
        } else {
            IActivityManager::class.java to activityManager()
        }
        val method = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "getAllRootTaskInfos" else "getAllStackInfos"
        val stacks = managerType.getMethod(method).invoke(manager) as List<*>
        stacks.filterNotNull().mapNotNullTo(mutableSetOf()) { stack ->
            val type = stack.javaClass
            if (!type.getField("visible").getBoolean(stack)) return@mapNotNullTo null
            val component = type.getField("topActivity").get(stack) as? ComponentName
            component?.packageName
        }
    }

    fun recentTasks(max: Int = MAX_TASKS): RecentTasks {
        val slice = call("read the recent tasks") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                taskManager().getRecentTasks(max, RECENT_IGNORE_UNAVAILABLE, Endpoints.USER_ID)
            } else {
                activityManager().getRecentTasks(max, RECENT_IGNORE_UNAVAILABLE, Endpoints.USER_ID)
            }
        } ?: return RecentTasks(emptyList())
        // lastActiveTime is SystemClock.elapsedRealtime() based; the wire carries wall-clock time.
        val wallOffset = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return RecentTasks(
            slice.list.mapNotNull { info ->
                val task = (info as? ActivityManager.RecentTaskInfo)
                    ?.let { toRecentTask(it, wallOffset) }
                    ?: return@mapNotNull null
                task.takeIf { isInstalled(it.packageName) }
            },
        )
    }

    fun startTask(taskId: Int) {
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
    fun removeTask(taskId: Int) {
        call("remove task $taskId") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                taskManager().removeTask(taskId)
            } else {
                activityManager().removeTask(taskId)
            }
        }
    }

    /**
     * Reads the task snapshot through `getTaskSnapshot` and writes it as JPEG into a pipe. The API
     * is called by uid 1000, which holds READ_FRAME_BUFFER; the daemon's vendor domain cannot read
     * `/data/system_ce`, so the file path is not used.
     */
    fun openSnapshot(taskId: Int): ParcelFileDescriptor {
        val floating = dockSplit.usesFullSnapshot(taskId)
        val bitmap = snapshotBitmap(taskId, floating)
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (failure: Throwable) {
            bitmap.recycle()
            if (failure is IOException) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "could not open a pipe for task $taskId: ${failure.describe()}",
                    failure,
                )
            }
            throw failure
        }
        val (read, write) = pipe
        try {
            Thread({ writeSnapshot(taskId, bitmap, write, floating) }, "tekit-snapshot").start()
        } catch (failure: Throwable) {
            for (end in pipe) {
                runCatching { end.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            }
            bitmap.recycle()
            throw failure
        }
        return read
    }

    private fun writeSnapshot(taskId: Int, bitmap: Bitmap, write: ParcelFileDescriptor, floating: Boolean) {
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, if (floating) 94 else JPEG_QUALITY, output)) {
                    Log.w(TAG, "could not encode the snapshot of task $taskId")
                }
            }
        } catch (failure: IOException) {
            Log.w(TAG, "could not write the snapshot of task $taskId: ${failure.describe()}")
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not write the snapshot of task $taskId: ${failure.describe()}", failure)
        } finally {
            bitmap.recycle()
        }
    }

    private fun snapshotBitmap(taskId: Int, floating: Boolean): Bitmap {
        val snapshot = call("read the snapshot of task $taskId") {
            val manager: Any = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                taskManager()
            } else {
                activityManager()
            }
            val method = manager.javaClass.getMethod(
                "getTaskSnapshot",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            method.invoke(manager, taskId, !floating)
        } ?: throw RpcException(ErrorCode.NOT_FOUND, "task $taskId has no snapshot")
        val graphicBuffer = try {
            snapshot.javaClass.getMethod("getSnapshot").invoke(snapshot)
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "the task snapshot of $taskId has no readable buffer: ${failure.describe()}",
                failure,
            )
        } ?: throw RpcException(ErrorCode.NOT_FOUND, "task $taskId has no snapshot buffer")
        val bitmap = try {
            TaskSnapshots.toBitmap(graphicBuffer)
        } catch (failure: ReflectiveOperationException) {
            val cause = (failure as? InvocationTargetException)?.targetException ?: failure
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not convert the snapshot buffer of task $taskId: ${cause.describe()}",
                cause,
            )
        }
        return bitmap ?: throw RpcException(
            ErrorCode.UNAVAILABLE,
            "could not read the snapshot buffer of task $taskId",
        )
    }

    @Suppress("DEPRECATION")
    private fun toRecentTask(info: ActivityManager.RecentTaskInfo, wallOffset: Long): RecentTask? {
        // Released builds can leave baseIntent null for tasks restored from disk, whatever the
        // SDK annotation says.
        val baseIntent: Intent? = info.baseIntent
        val base = info.baseActivity ?: baseIntent?.component
        val fields = RecentTaskFields(
            userId = intField(info, USER_ID_FIELD),
            taskId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.taskId
            } else {
                info.persistentId
            },
            packageName = base?.packageName.orEmpty(),
            baseActivity = base?.flattenToString(),
            topActivity = info.topActivity?.flattenToString(),
            label = info.taskDescription?.label?.takeIf { it.isNotBlank() },
            lastActiveTime = longField(info, LAST_ACTIVE_TIME_FIELD),
            running = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isRunning
            } else {
                info.id != UNKNOWN_TASK_ID
            },
        )
        return mapRecentTask(fields, wallOffset)
    }

    private fun isInstalled(packageName: String): Boolean {
        val packages = runtime.packages ?: return true
        return try {
            packages.getPackageUid(packageName)
            true
        } catch (failure: RpcException) {
            failure.code != ErrorCode.NOT_FOUND
        }
    }

    /** `userId` and `lastActiveTime` are hidden fields of RecentTaskInfo (Android 9) or TaskInfo. */
    private fun intField(info: ActivityManager.RecentTaskInfo, name: String): Int =
        hiddenField(info, name) as Int

    private fun longField(info: ActivityManager.RecentTaskInfo, name: String): Long =
        hiddenField(info, name) as Long

    private fun hiddenField(info: ActivityManager.RecentTaskInfo, name: String): Any = try {
        info.javaClass.getField(name).get(info)
            ?: throw RpcException(ErrorCode.INTERNAL, "RecentTaskInfo.$name is null")
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "RecentTaskInfo.$name is unavailable: ${failure.describe()}",
            failure,
        )
    }

    /** A dead system service is UNAVAILABLE; a refused call PERMISSION_DENIED; an unknown task NOT_FOUND. */
    internal inline fun <T> call(what: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        val cause = failure.targetException ?: failure
        val code = when (cause) {
            is SecurityException -> ErrorCode.PERMISSION_DENIED
            is RemoteException -> ErrorCode.UNAVAILABLE
            is IllegalArgumentException -> ErrorCode.NOT_FOUND
            else -> ErrorCode.INTERNAL
        }
        throw RpcException(code, "could not $what: ${cause.describe()}", cause)
    } catch (failure: RemoteException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "could not $what: ${failure.describe()}", failure)
    } catch (failure: SecurityException) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, "could not $what: ${failure.describe()}", failure)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.NOT_FOUND, "could not $what: ${failure.describe()}", failure)
    } catch (failure: LinkageError) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "the task service binder changed shape while trying to $what: ${failure.describe()}",
            failure,
        )
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(ErrorCode.UNAVAILABLE, "the task service cannot $what: ${failure.describe()}", failure)
    }

    internal fun activityManager(): IActivityManager =
        IActivityManager.Stub.asInterface(ServiceManager.getService(ACTIVITY_SERVICE))
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the activity manager is unavailable")

    private fun taskManager(): IActivityTaskManager =
        runtime.session?.activityTaskManager
            ?: throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the App did not pass the activity task manager",
            )

    private companion object {
        const val TAG = "tekit-daemon-snapshot"
        const val MAX_TASKS = 32
        const val ACTIVITY_SERVICE = "activity"
        const val USER_ID_FIELD = "userId"
        const val LAST_ACTIVE_TIME_FIELD = "lastActiveTime"
        const val UNKNOWN_TASK_ID = -1
        const val JPEG_QUALITY = 85

        /** ActivityManager.RECENT_IGNORE_UNAVAILABLE: skip tasks whose app is gone. */
        const val RECENT_IGNORE_UNAVAILABLE = 0x0002
    }
}

/** The fields the daemon reads from one `RecentTaskInfo`, independent of the hidden API shape. */
internal data class RecentTaskFields(
    val userId: Int,
    val taskId: Int,
    val packageName: String,
    val baseActivity: String?,
    val topActivity: String?,
    val label: String?,
    val lastActiveTime: Long,
    val running: Boolean,
)

/**
 * Narrows one task to the wire DTO: user 0 only, and only tasks whose root package is known.
 * [wallOffset] turns the elapsed-realtime [RecentTaskFields.lastActiveTime] into wall clock.
 */
internal fun mapRecentTask(fields: RecentTaskFields, wallOffset: Long): RecentTask? {
    if (fields.userId != Endpoints.USER_ID) {
        return null
    }
    if (fields.packageName.isBlank()) {
        return null
    }
    return RecentTask(
        taskId = fields.taskId,
        packageName = fields.packageName,
        baseActivity = fields.baseActivity,
        topActivity = fields.topActivity,
        label = fields.label,
        lastActiveAt = fields.lastActiveTime + wallOffset,
        running = fields.running,
    )
}
