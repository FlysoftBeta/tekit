package app.tekit.daemon.core

import android.net.LocalServerSocket
import android.os.Looper
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.Uids
import app.tekit.protocol.describe
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Startup shared by both teksystemd entrypoints: instance lock, main Looper, system Context, the
 * shared runtime and its background tasks. The boot entrypoint additionally starts the deployment
 * decision machine before the process turns into the ordinary runtime daemon.
 */
internal object SystemdProcess {
    private var instanceLock: LocalServerSocket? = null

    fun start(entrypoint: String, startBoot: ((CoroutineScope, SystemdRuntime) -> Unit)? = null) {
        // Only the boot entrypoint displaces a running instance: a redeployment must replace it,
        // while a repeated runtime start leaves the running daemon alone.
        val lock = SystemdLock.acquire(takeOver = startBoot != null)
        if (lock == null) {
            Log.e(TAG, "another teksystemd instance holds the ${Endpoints.SYSTEMD_LOCK_NAME} lock")
            exitProcess(1)
        }
        instanceLock = lock
        SystemdLock.serve(lock)
        CgroupDetach.detach(Role.SYSTEMD.processName)
        DaemonEnv.setProcessName(Role.SYSTEMD.processName)
        if (DaemonEnv.uid != Uids.SYSTEM) {
            Log.w(TAG, "teksystemd runs as uid ${DaemonEnv.uid}; some Android APIs may be denied")
        }
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        val system = try {
            SystemContext.create()
        } catch (failure: RpcException) {
            Log.e(TAG, "cannot start without a system Context: ${failure.describe()}", failure)
            exitProcess(1)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runtime = SystemdRuntime(scope, system)
        // The boot entrypoint owns the rootd retries with its own bounded client() calls; a second
        // loop in the background would only compete for the link and eat into that budget. It takes
        // over once the deployment is done and Tekboot hands the process the runtime role.
        runtime.start(backgroundRootd = startBoot == null)
        startBoot?.invoke(scope, runtime)
        Log.i(TAG, "teksystemd ($entrypoint) started as uid ${DaemonEnv.uid}")
        Looper.loop()
    }

    private const val TAG = "teksystemd"
}
