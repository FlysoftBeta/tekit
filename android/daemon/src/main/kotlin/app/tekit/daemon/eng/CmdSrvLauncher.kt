package app.tekit.daemon.eng

import android.net.LocalSocket
import android.net.LocalSocketAddress
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException

internal interface CmdSrvLauncher {
    fun launch(token: String)
}

/**
 * Asks the engineering-mode command service to start cmdsrv. That service runs the command in its
 * own privileged context; cmdsrv is deliberately not a child of eng. The service is reachable only
 * through the abstract socket `cmd_skt` and takes one shell command line, exactly like the
 * prototype.
 *
 * The command is queued by writing it; the launcher does not wait for the service's echo. Reading
 * back would need a timeout, and Android reports that timeout as a generic EAGAIN IOException,
 * which is indistinguishable from a failed launch.
 */
internal class CmdSktLauncher : CmdSrvLauncher {
    override fun launch(token: String) {
        val command = buildString {
            append("nohup /system/bin/app_process -Djava.class.path=")
            append(shellQuote(DaemonEnv.apkPath))
            append(" /system/bin --nice-name=tekit-cmdsrv ")
            append(Endpoints.CMDSRV_MAIN)
            append(" --token ")
            append(token)
            append(" </dev/null >/dev/null 2>&1 &")
        }
        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress(CMD_SKT, LocalSocketAddress.Namespace.ABSTRACT))
            socket.getOutputStream().apply {
                write(command.toByteArray(Charsets.UTF_8))
                flush()
            }
            socket.shutdownOutput()
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not start cmdsrv through the engineering-mode cmd_skt socket: ${failure.message}",
                failure,
            )
        } finally {
            try {
                socket.close()
            } catch (failure: IOException) {
                // Closing is the release point; nothing remains to report.
            }
        }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val CMD_SKT = "cmd_skt"
    }
}
