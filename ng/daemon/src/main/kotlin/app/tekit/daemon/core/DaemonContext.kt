package app.tekit.daemon.core

import android.content.Context
import android.util.Log
import java.lang.reflect.InvocationTargetException

/**
 * A system Context without an ActivityManager ProcessRecord. Every daemon process is started by
 * app_process, so the Context comes from ActivityThread.systemMain().
 */
internal class DaemonContext private constructor(val context: Context) {
    fun appUid(packageName: String): Int = try {
        context.packageManager.getPackageUid(packageName, 0)
    } catch (failure: RuntimeException) {
        -1
    }

    companion object {
        private const val TAG = "tekit-daemon"

        fun create(): DaemonContext = try {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getMethod("systemMain").invoke(null)
            val context = threadClass.getMethod("getSystemContext").invoke(thread) as Context
            DaemonContext(context)
        } catch (failure: InvocationTargetException) {
            Log.e(TAG, "could not create the system Context", failure.targetException)
            throw failure.targetException
        } catch (failure: ReflectiveOperationException) {
            Log.e(TAG, "could not create the system Context", failure)
            throw failure
        } catch (failure: LinkageError) {
            Log.e(TAG, "could not create the system Context", failure)
            throw failure
        }
    }
}
