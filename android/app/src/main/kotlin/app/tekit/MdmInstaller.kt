package app.tekit

import android.content.Context
import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stages a downloaded APK on shared storage and asks teksystemd to write the MDM row and install
 * it. Uninstall goes through PackageManager in teksystemd; every OEM broadcast
 * is sent by teksystemd.
 */
internal class MdmInstaller(private val context: Context) {
    suspend fun install(apk: File, app: MdmApp, md5: String) = withContext(Dispatchers.IO) {
        val publicApk = publish(apk, md5)
        SystemdConnection.call(
            Methods.SystemdMdmInstall,
            MdmInstallParams(app = app, path = publicApk.absolutePath),
        )
        if (!publicApk.delete()) {
            Log.w(TAG, "could not remove ${publicApk.absolutePath}")
        }
    }

    private fun publish(apk: File, md5: String): File = try {
        publishInternal(apk, md5)
    } catch (failure: RpcException) {
        throw failure
    } catch (failure: Exception) {
        throw RpcException(ErrorCode.IO_ERROR, "无法公开 APK: ${failure.describe()}", failure)
    }

    private fun publishInternal(apk: File, md5: String): File {
        val external = context.getExternalFilesDir(null)
            ?: throw RpcException(ErrorCode.IO_ERROR, "外部存储不可用")
        val directory = File(external, "tekit")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw RpcException(ErrorCode.IO_ERROR, "无法创建 ${directory.absolutePath}")
        }
        val target = File(directory, "$md5.apk")
        if (target.isFile && target.length() == apk.length()) {
            try {
                if (md5Hex(target) == md5) {
                    return target
                }
            } catch (failure: IOException) {
                Log.w(TAG, "could not verify ${target.absolutePath}; copying it again", failure)
            }
        }
        val temp = File(directory, "$md5.apk.tmp")
        try {
            apk.inputStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    throw RpcException(ErrorCode.IO_ERROR, "无法写入 ${target.absolutePath}")
                }
            }
        } finally {
            temp.delete()
        }
        return target
    }

    private companion object {
        const val TAG = "tekit-mdm"
    }
}
