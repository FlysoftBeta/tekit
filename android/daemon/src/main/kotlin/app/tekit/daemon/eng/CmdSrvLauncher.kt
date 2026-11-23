package app.tekit.daemon.eng

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemProperties
import android.system.Os
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.zip.ZipFile

internal interface CmdSrvLauncher {
    fun launch(token: String)
}

/**
 * Starts the static native cmdsrv through the engineering-mode command socket. No ART and no APK
 * classpath are involved here: the command service only has to execute one self-contained binary,
 * which is the same requirement the C prototype proved.
 */
internal class CmdSktLauncher : CmdSrvLauncher {
    override fun launch(token: String) {
        enableCommandService()
        val binary = NativeBinary.ensureExtracted()
        val command = buildString {
            append("nohup ")
            append(shellQuote(binary.absolutePath))
            append(" --token ")
            append(token)
            append(" </dev/null >/dev/null 2>&1 &")
        }
        val deadline = System.currentTimeMillis() + COMMAND_SERVICE_DEADLINE_MS
        val socket = connectCommandService(deadline)
        try {
            socket.soTimeout = RESPONSE_TIMEOUT_MS
            socket.getOutputStream().apply {
                write((command + "\n").toByteArray(Charsets.UTF_8))
                flush()
            }
            // The service reads until EOF, then popen()s the command and writes the result.
            // Shutdown the write side only after the command is complete; keep reading so a
            // short response is drained, but never wait forever for the service to close.
            try {
                socket.shutdownOutput()
            } catch (_: IOException) {
                // The service may have already closed; the command is already written.
            }
            try {
                socket.getInputStream().use { input ->
                    val buffer = ByteArray(256)
                    while (input.read(buffer) != -1) {
                        // Drain output; launching cmdsrv does not need its text.
                    }
                }
            } catch (_: SocketTimeoutException) {
                // The command has been delivered; some command-service builds keep the socket
                // open after writing the result.
            } catch (_: IOException) {
                // The command service may close the socket after executing; launch already sent.
            }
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

    private fun enableCommandService() {
        try {
            SystemProperties.set(CMD_SERVICE_PROPERTY, "enable")
        } catch (failure: RuntimeException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "could not set $CMD_SERVICE_PROPERTY: ${failure.message}",
                failure,
            )
        } catch (failure: LinkageError) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not set $CMD_SERVICE_PROPERTY: ${failure.message}",
                failure,
            )
        }
    }

    private fun connectCommandService(deadline: Long): LocalSocket {
        var last: IOException? = null
        while (true) {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(CMD_SKT, LocalSocketAddress.Namespace.ABSTRACT))
                return socket
            } catch (failure: IOException) {
                last = failure
                try {
                    socket.close()
                } catch (_: IOException) {
                    // Retry with a fresh socket.
                }
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "could not start cmdsrv through the engineering-mode cmd_skt socket: " +
                        (last.message ?: "socket did not appear"),
                    last,
                )
            }
            Thread.sleep(minOf(CONNECT_RETRY_MS, remaining))
        }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val CMD_SKT = "cmd_skt"
        const val CMD_SERVICE_PROPERTY = "persist.sys.cmdservice.enable"
        const val COMMAND_SERVICE_DEADLINE_MS = 1_000L
        const val CONNECT_RETRY_MS = 100L
        const val RESPONSE_TIMEOUT_MS = 5_000
    }
}

/**
 * The native daemon ships as an APK asset. It is extracted to /data/local/tmp because that is a
 * directory the command service can execute from; app-private directories are not executable on
 * modern Android.
 */
internal object NativeBinary {
    private val TARGET = Endpoints.CMDSRV_PATH
    private const val MODE = 0b111_101_101

    @Volatile
    private var extracted: File? = null

    fun ensureExtracted(): File {
        // The App activation runs eng as uid 1000, which cannot create files in /data/local/tmp.
        // In that case the boot installer is responsible for placing the binary; eng must not try
        // to extract (or even stat) it. Shell/root bootstrap paths can still self-extract.
        if (DaemonEnv.uid != 0 && DaemonEnv.uid != 2000) {
            return File(TARGET)
        }
        extracted?.let { if (it.isFile) return it }
        synchronized(this) {
            extracted?.let { if (it.isFile) return it }
            val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "x86_64" }
                ?: throw RpcException(ErrorCode.BAD_REQUEST, "unsupported ABI for the native daemon")
            val entryName = "assets/cmdsrv/$abi/tekit-cmdsrv"
            val target = File(TARGET)
            val temp = File("$TARGET.tmp.${DaemonEnv.pid}")
            try {
                ZipFile(DaemonEnv.apkPath).use { zip ->
                    val entry = zip.getEntry(entryName)
                        ?: throw RpcException(ErrorCode.IO_ERROR, "APK has no $entryName")
                    zip.getInputStream(entry).use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                Os.chmod(temp.absolutePath, MODE)
                if (!temp.renameTo(target)) {
                    target.delete()
                    if (!temp.renameTo(target)) {
                        throw RpcException(ErrorCode.IO_ERROR, "could not move the native daemon into $TARGET")
                    }
                }
                extracted = target
                return target
            } catch (failure: IOException) {
                temp.delete()
                throw RpcException(ErrorCode.IO_ERROR, "could not extract the native daemon: ${failure.message}", failure)
            } catch (failure: RpcException) {
                temp.delete()
                throw failure
            }
        }
    }
}
