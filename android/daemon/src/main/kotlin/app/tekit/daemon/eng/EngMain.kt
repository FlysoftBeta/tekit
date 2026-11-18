package app.tekit.daemon.eng

import android.net.LocalServerSocket
import android.system.Os
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.Modes
import app.tekit.protocol.Role
import java.io.IOException
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking

internal val engLogTag = DaemonEnv.tag(Role.ENG)

object EngMain {
    private lateinit var instanceLock: LocalServerSocket

    @JvmStatic
    fun main(args: Array<String>) {
        val uid = Os.getuid()
        val mode = Modes.forUid(uid) ?: run {
            Log.e(engLogTag, "Unsupported eng uid $uid")
            exitProcess(1)
        }
        try {
            instanceLock = LocalServerSocket(Endpoints.ENG_LOCK_NAME)
        } catch (e: IOException) {
            Log.e(engLogTag, "already running", e)
            exitProcess(1)
        }

        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val supervisor = Supervisor(mode)
            val peerHandlers = Handlers().apply {
                on(Methods.Ping) { DaemonEnv.ping(Role.ENG) }
            }
            val adb = AdbLink(scope, supervisor, peerHandlers)
            val cmdSrv = CmdSrvLink(scope, supervisor, peerHandlers, DetachedShellLauncher())
            val appHandlers = Handlers().also { EngOperations(supervisor, adb, cmdSrv).register(it) }
            adb.start()
            AppLink(scope, supervisor, appHandlers).start()
            awaitCancellation()
        }
    }
}
