package app.tekit.daemon.systemd

import android.net.LocalServerSocket
import android.os.Looper
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Entry point of the Kotlin system daemon. Started by the engineering-mode script extracted from
 * `current/teksystemd`, as uid 1000.
 */
object SystemdMain {
    private lateinit var instanceLock: LocalServerSocket

    @JvmStatic
    fun main(args: Array<String>) {
        val bootstrapMode = args.contains("--bootstrap")
        try {
            instanceLock = LocalServerSocket(Endpoints.SYSTEMD_LOCK_NAME)
        } catch (failure: IOException) {
            Log.e(TAG, "teksystemd is already running", failure)
            exitProcess(1)
        }
        if (DaemonEnv.uid != 1000) {
            Log.w(TAG, "teksystemd runs as uid ${DaemonEnv.uid}; some Android APIs may be denied")
        }
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
        setProcessName("teksystemd")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val system = try {
            SystemContext.create()
        } catch (failure: RpcException) {
            Log.e(TAG, "cannot start without a system Context", failure)
            exitProcess(1)
        }
        val daemon = SystemdDaemon(scope, system, bootstrapMode)
        daemon.start()
        Log.i(TAG, "teksystemd ${if (bootstrapMode) "bootstrap" else "daemon"} started as uid ${DaemonEnv.uid}")
        Looper.loop()
    }

    private fun setProcessName(name: String) {
        try {
            val processClass = Class.forName("android.os.Process")
            processClass.getMethod("setArgV0", String::class.java).invoke(null, name)
        } catch (failure: ReflectiveOperationException) {
            Log.w(TAG, "could not set the process name", failure)
        }
    }

    private const val TAG = "teksystemd"
}
