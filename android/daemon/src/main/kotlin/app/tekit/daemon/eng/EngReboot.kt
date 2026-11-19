package app.tekit.daemon.eng

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException

/** Reboots the device. Only uid 0 can run `/system/bin/reboot`; others get the kernel's refusal. */
internal object EngReboot {
    fun reboot() {
        val process = try {
            ProcessBuilder(REBOOT_BINARY).start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not run $REBOOT_BINARY: ${failure.message}", failure)
        }
        val status = try {
            process.waitFor()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RpcException(ErrorCode.INTERNAL, "interrupted while running $REBOOT_BINARY", failure)
        }
        if (status != 0) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "$REBOOT_BINARY exited with $status")
        }
    }

    private const val REBOOT_BINARY = "/system/bin/reboot"
}
