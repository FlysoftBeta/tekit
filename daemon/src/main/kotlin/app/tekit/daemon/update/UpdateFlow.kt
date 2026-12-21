package app.tekit.daemon.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallReceipt
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** PackageManager facts for the installed Primary. */
internal data class InstalledUpdateApp(
    val versionCode: Long,
    val versionName: String?,
    val signature: String,
    val sourceDir: String,
)

internal interface UpdateInstallSteps {
    fun installManagedFromStream()
    fun readManagedInstalled(): InstalledUpdateApp
    fun managedSessionStillAttached(): Boolean
    fun scheduleRestartFrom(sourceDir: String)
    fun recordError(message: String)
}

/** Confirms the installed APK before returning success or scheduling a restart. */
internal class UpdateFlow(
    private val request: UpdateRequest,
    private val steps: UpdateInstallSteps,
) {
    fun run(): UpdateInstallReceipt {
        val current = steps.readManagedInstalled()
        if (!request.signature.equals(current.signature, ignoreCase = true)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "the update signer does not match the installed Primary",
            )
        }
        if (request.versionCode < current.versionCode) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "update version ${request.versionCode} is lower than the installed " +
                    "${current.versionCode}",
            )
        }

        return try {
            steps.installManagedFromStream()
            val installed = confirmedInstalled()
            steps.scheduleRestartFrom(installed.sourceDir)
            installed.receipt
        } catch (failure: Exception) {
            recover(failure)
            throw failure
        }
    }

    private data class ConfirmedUpdate(val sourceDir: String, val receipt: UpdateInstallReceipt)

    private fun confirmedInstalled(): ConfirmedUpdate {
        val installed = try {
            steps.readManagedInstalled()
        } catch (failure: Exception) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not read the installed Primary after update.install",
                failure,
            )
        }
        if (!request.signature.equals(installed.signature, ignoreCase = true)) {
            throw RpcException(ErrorCode.INTERNAL, "the installed Primary has a different signer")
        }
        if (installed.versionCode != request.versionCode.toLong() ||
            installed.versionName != request.versionName
        ) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "Primary reports Android version ${installed.versionName} (${installed.versionCode}), " +
                    "expected ${request.versionName} (${request.versionCode})",
            )
        }
        val md5 = verifiedInstalledDigest(installed.sourceDir)
        return ConfirmedUpdate(
            sourceDir = installed.sourceDir,
            receipt = UpdateInstallReceipt(versionCode = installed.versionCode.toInt(), md5 = md5),
        )
    }

    private fun verifiedInstalledDigest(sourceDir: String): String {
        val digest = MessageDigest.getInstance("MD5")
        val size = try {
            File(sourceDir).inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (total <= request.size) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    digest.update(buffer, 0, read)
                }
                total
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read the installed Primary APK", failure)
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "not allowed to read the installed Primary APK",
                failure,
            )
        }
        if (size != request.size) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "the installed Primary APK size does not match the requested ${request.size} bytes",
            )
        }
        val md5 = digest.digest().lowercaseHex()
        if (md5 != request.md5) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "the installed Primary APK digest does not match the request",
            )
        }
        return md5
    }

    private fun recover(failure: Exception) {
        val installed = try {
            confirmedInstalled()
        } catch (readFailure: Exception) {
            val session = if (steps.managedSessionStillAttached()) "still attached" else "gone or changed"
            steps.recordError(
                "update.install failed with the Primary session $session: ${failure.describe()}. " +
                    "The requested APK could not be confirmed: ${readFailure.describe()}",
            )
            return
        }
        steps.recordError(
            "update.install failed but the requested Primary APK is installed. " +
                "Scheduling restart from its installed path: ${failure.describe()}",
        )
        try {
            steps.scheduleRestartFrom(installed.sourceDir)
        } catch (scheduleFailure: Exception) {
            steps.recordError(
                "update.install could not schedule the restart from Primary: ${scheduleFailure.describe()}",
            )
        }
    }
}

internal fun ByteArray.lowercaseHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
