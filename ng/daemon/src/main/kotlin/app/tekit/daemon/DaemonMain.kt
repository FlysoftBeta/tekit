package app.tekit.daemon

import android.os.Looper
import android.system.Os
import android.util.Log
import app.tekit.daemon.core.CgroupDetach
import app.tekit.daemon.core.DaemonContext
import app.tekit.daemon.mdm.SelfRegistration
import kotlin.system.exitProcess

/**
 * Entry point of the uid-1000 daemon. The App starts this class from its own installed APK:
 *
 *   CLASSPATH=/data/app/.../base.apk app_process /system/bin --nice-name=daemon \
 *       app.tekit.daemon.DaemonMain
 */
object DaemonMain {
    private const val TAG = "tekit-daemon"

    @JvmStatic
    fun main(args: Array<String>) {
        runCatching { Os.setsid() }
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        Log.i(TAG, "starting as uid ${android.os.Process.myUid()}")
        CgroupDetach.detach("daemon")

        val lock = DaemonLock.acquire() ?: exitProcess(1)
        val context = try {
            DaemonContext.create()
        } catch (failure: Throwable) {
            Log.e(TAG, "could not create the daemon context", failure)
            lock.close()
            exitProcess(1)
        }
        val appUid = context.appUid(SelfRegistration.APP_PACKAGE)
        val server = DaemonServer(context.context, appUid, lock)
        BridgeClient(server).start()
        Log.i(TAG, "daemon ready; bridge is starting")
        Looper.loop()
    }
}
