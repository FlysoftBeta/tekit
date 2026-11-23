package app.tekit.daemon.eng

import android.system.ErrnoException
import android.system.Os
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The launcher App activation types into the engineering-mode shell. It is rewritten on every eng
 * start so it always points at the currently installed APK.
 */
internal object EngLauncherScript {
    private const val SCRIPT_MODE = 0b111_101_101

    private const val CONTENT = """#!/system/bin/sh
exec /system/bin/app_process -Djava.class.path="$(/system/bin/pm path ${Endpoints.APP_PACKAGE} | /system/bin/head -n 1 | /system/bin/sed 's/^package://')" \
    /system/bin --nice-name=tekit-eng ${Endpoints.ENG_MAIN}
"""

    fun write() {
        val path = Paths.get(Endpoints.ENG_SCRIPT_PATH)
        try {
            Files.createDirectories(path.parent)
            Files.write(path, CONTENT.toByteArray(StandardCharsets.UTF_8))
            Os.chmod(Endpoints.ENG_SCRIPT_PATH, SCRIPT_MODE)
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not write ${Endpoints.ENG_SCRIPT_PATH}: ${failure.message}",
                failure,
            )
        } catch (failure: ErrnoException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not chmod ${Endpoints.ENG_SCRIPT_PATH}: ${failure.message}",
                failure,
            )
        }
    }
}
