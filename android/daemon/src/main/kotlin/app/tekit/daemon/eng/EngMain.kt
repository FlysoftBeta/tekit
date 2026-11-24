package app.tekit.daemon.eng

import android.net.LocalServerSocket
import android.system.Os
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.Role
import java.io.IOException
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch

internal val engLogTag = DaemonEnv.tag(Role.ENG)

object EngMain {
    private lateinit var instanceLock: LocalServerSocket

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            instanceLock = LocalServerSocket(Endpoints.ENG_LOCK_NAME)
        } catch (e: IOException) {
            Log.e(engLogTag, "eng is already running", e)
            exitProcess(1)
        }
        if (Os.getuid() != 0) {
            Log.w(engLogTag, "eng runs as uid ${Os.getuid()}; privileged operations will be refused")
        }

        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val supervisor = Supervisor()
            val peerHandlers = Handlers().apply {
                on(Methods.Ping) { DaemonEnv.ping(Role.ENG) }
            }
            val adb = AdbLink(scope, supervisor, peerHandlers)
            val cmdSrv = CmdSrvLink(scope, supervisor, CmdSktLauncher())
            val mdm = MdmOperations(cmdSrv)
            val systemUpdateWindow = SystemUpdateWindow(scope)
            val watchdog = SelfMdmWatchdog(scope, mdm, systemUpdateWindow)
            val bootstrap = EngBootstrap(scope, mdm, watchdog)
            val appHandlers = Handlers().also {
                EngOperations(supervisor, adb, cmdSrv, mdm, bootstrap, systemUpdateWindow).register(it)
            }

            try {
                EngLauncherScript.write()
            } catch (failure: Exception) {
                Log.e(engLogTag, "Could not write ${Endpoints.ENG_SCRIPT_PATH}", failure)
            }

            adb.start()
            AppLink(scope, supervisor, appHandlers).start()
            scope.launch(Dispatchers.IO) { mdm.applyVisibility() }
            bootstrap.start()
            awaitCancellation()
        }
    }
}
