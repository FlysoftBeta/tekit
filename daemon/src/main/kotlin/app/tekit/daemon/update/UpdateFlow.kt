package app.tekit.daemon.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallReceipt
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

/** Checks replacement eligibility and confirms the installed APK before returning a receipt. */
internal class UpdateFlow(
    private val request: UpdateRequest,
    private val readInstalled: () -> InstalledUpdateApp,
    private val install: (InstalledUpdateApp) -> Unit,
) {
    fun run(): UpdateInstallReceipt {
        val current = readInstalled()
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

        install(current)
        val installed = try {
            readInstalled()
        } catch (failure: Exception) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not read the installed Primary after update.install",
                failure,
            )
        }
        return request.confirmInstalled(installed)
    }
}

internal fun UpdateRequest.confirmInstalled(installed: InstalledUpdateApp): UpdateInstallReceipt {
    if (!signature.equals(installed.signature, ignoreCase = true)) {
        throw RpcException(ErrorCode.INTERNAL, "the installed Primary has a different signer")
    }
    if (installed.versionCode != versionCode.toLong() || installed.versionName != versionName) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "Primary reports Android version ${installed.versionName} (${installed.versionCode}), " +
                "expected $versionName ($versionCode)",
        )
    }
    val digest = MessageDigest.getInstance("MD5")
    val actualSize = try {
        File(installed.sourceDir).inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (total <= size) {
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
        throw RpcException(ErrorCode.IO_ERROR, "not allowed to read the installed Primary APK", failure)
    }
    if (actualSize != size) {
        throw RpcException(
            ErrorCode.INTERNAL,
            "the installed Primary APK size does not match the requested $size bytes",
        )
    }
    val actualMd5 = digest.digest().lowercaseHex()
    if (actualMd5 != md5) {
        throw RpcException(ErrorCode.INTERNAL, "the installed Primary APK digest does not match the request")
    }
    return UpdateInstallReceipt(installed.versionCode.toInt(), actualMd5)
}

internal fun ByteArray.lowercaseHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
