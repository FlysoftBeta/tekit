package app.tekit.daemon.eng

import app.tekit.daemon.common.AppProcess
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException

internal interface CmdSrvLauncher {
    fun launch(token: String)
}

/** Provisional detached launcher, replaceable through [CmdSrvLauncher]. */
internal class DetachedShellLauncher : CmdSrvLauncher {
    override fun launch(token: String) {
        val command = AppProcess.command(Endpoints.CMDSRV_MAIN, "tekit-cmdsrv", listOf("--token", token))
            .joinToString(" ") { argument -> "'${argument.replace("'", "'\\''")}'" }
        val status = try {
            ProcessBuilder("/system/bin/sh", "-c", "$command </dev/null >/dev/null 2>&1 &")
                .start()
                .waitFor()
        } catch (e: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "cmdsrv launcher failed: ${e.message}", e)
        }
        if (status != 0) throw RpcException(ErrorCode.INTERNAL, "cmdsrv launcher exited with status $status")
    }
}
