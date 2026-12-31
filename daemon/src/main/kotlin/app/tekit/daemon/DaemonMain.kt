package app.tekit.daemon

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.os.Process
import android.os.ServiceManager
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import kotlin.system.exitProcess

/**
 * The `app_process` entrypoint. Every start probes the hydration state; there is no startup mode.
 * `--replace` makes a new process in user 0 take the instance from a live holder.
 *
 * The process runs as the system uid (app id 1000) in user 0. In another user, with
 * `--jump-engineermode`, it opens the engineering mode in user 0 and exits; the jump never takes
 * the instance lock or creates a runtime. Any other uid is refused. The class name is wire-visible
 * because the App's activation command starts `app.tekit.daemon.DaemonMain`.
 */
object DaemonMain {
    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        val entry = parseEntry(args)
        if (entry == null) {
            exitProcess(1)
        }
        when (launchDecision(Process.myUid(), entry.jumpEngineerMode)) {
            LaunchDecision.RUN -> Unit
            LaunchDecision.JUMP -> {
                if (!jumpToEngineerMode()) exitProcess(1)
                exitProcess(0)
            }
            LaunchDecision.REFUSE -> {
                Log.e(
                    TAG,
                    "tekit-daemon must run as uid 1000 in user ${Endpoints.USER_ID}; " +
                        "uid ${Process.myUid()} is refused",
                )
                exitProcess(1)
            }
        }
        try {
            Os.setsid()
        } catch (failure: ErrnoException) {
            Log.w(TAG, "could not start a new session: ${failure.describe()}")
        }
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
        setProcessName(Endpoints.DAEMON_NICE_NAME)
        val runtime = DaemonRuntime()
        try {
            if (!runtime.start(entry.replace, entry.openCompanion)) {
                exitProcess(0)
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "tekit-daemon failed to start: ${failure.describe()}", failure)
            exitProcess(1)
        }
        Looper.loop()
    }

    internal data class Entry(
        val replace: Boolean = false,
        val jumpEngineerMode: Boolean = false,
        val openCompanion: Boolean = false,
    )

    internal fun parseEntry(args: Array<String>): Entry? {
        var replace = false
        var jumpEngineerMode = false
        var openCompanion = false
        for (option in args) {
            when (option) {
                "--replace" -> replace = true
                "--jump-engineermode" -> jumpEngineerMode = true
                "--open-companion" -> openCompanion = true
                else -> {
                    Log.e(TAG, "unknown tekit-daemon option: $option")
                    return null
                }
            }
        }
        return Entry(replace, jumpEngineerMode, openCompanion)
    }

    private fun jumpToEngineerMode(): Boolean = try {
        val am = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: error("the activity manager is unavailable")
        val start = IActivityManager::class.java.methods.single {
            it.name == "startActivityAsUser" && it.parameterTypes.size == 11
        }
        val intent = Intent()
            .setComponent(ComponentName(Endpoints.ENGINEER_MODE_PACKAGE, Endpoints.ENGINEER_MODE_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val result = try {
            start.invoke(
                am,
                null,
                "android",
                intent,
                null,
                null,
                null,
                0,
                0,
                null,
                null,
                Endpoints.USER_ID,
            ) as Int
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
        if (result < 0) {
            error("startActivityAsUser returned $result for ${Endpoints.ENGINEER_MODE_ACTIVITY}")
        }
        Log.i(TAG, "opened ${Endpoints.ENGINEER_MODE_ACTIVITY} in user ${Endpoints.USER_ID}")
        true
    } catch (failure: Throwable) {
        Log.e(TAG, "could not open the engineering mode: ${failure.describe()}", failure)
        false
    }

    private fun setProcessName(name: String) {
        try {
            Class.forName("android.os.Process")
                .getMethod("setArgV0", String::class.java)
                .invoke(null, name)
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not set the process name to $name: ${failure.describe()}")
        } catch (failure: LinkageError) {
            Log.w(TAG, "could not set the process name to $name: ${failure.describe()}")
        }
    }

    private const val TAG = "tekit-daemon"
}

/** What a starting `DaemonMain` does for the uid it runs as. */
internal enum class LaunchDecision {
    /** System uid in user 0: take or attach to the daemon instance. */
    RUN,

    /** System uid in another user with `--jump-engineermode`: open engineering mode in user 0. */
    JUMP,

    /** Any other uid: refuse to run. */
    REFUSE,
}

internal fun launchDecision(uid: Int, jumpEngineerMode: Boolean): LaunchDecision {
    if (uid < 0 || uid % UID_PER_USER_RANGE != SYSTEM_APP_ID) return LaunchDecision.REFUSE
    if (uid / UID_PER_USER_RANGE == Endpoints.USER_ID) return LaunchDecision.RUN
    return if (jumpEngineerMode) LaunchDecision.JUMP else LaunchDecision.REFUSE
}

private const val UID_PER_USER_RANGE = 100_000
private const val SYSTEM_APP_ID = 1000
