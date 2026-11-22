package app.tekit.daemon.eng

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException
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
        val binary = NativeBinary.ensureExtracted()
        val command = buildString {
            append("nohup ")
            append(shellQuote(binary.absolutePath))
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
            // The command service writes its result and then closes; closing or shutting down
            // the write side immediately can make it drop the command before popen() runs.
            socket.inputStream.use { input ->
                val buffer = ByteArray(256)
                while (input.read(buffer) != -1) {
                    // Drain output so the service can finish the command.
                }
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

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val CMD_SKT = "cmd_skt"
    }
}

/**
 * The native daemon ships as an APK asset. It is extracted to /data/local/tmp because that is a
 * directory the command service can execute from; app-private directories are not executable on
 * modern Android.
 */
internal object NativeBinary {
    private const val TARGET = "/data/local/tmp/tekit-cmdsrv"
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
