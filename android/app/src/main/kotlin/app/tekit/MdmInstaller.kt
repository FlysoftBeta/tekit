package app.tekit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stages a downloaded APK on shared storage and asks teksystemd to run the OEM broadcast install.
 * Uninstall goes through PackageManager in teksystemd; the App keeps no OEM binder.
 */
internal class MdmInstaller(private val context: Context) {
    suspend fun install(apk: File, md5: String) = withContext(Dispatchers.IO) {
        val publicApk = publish(apk, md5)
        val archive = context.packageManager.getPackageArchiveInfo(publicApk.absolutePath, 0)
            ?: throw RpcException(ErrorCode.INTERNAL, "无法读取 ${publicApk.name} 的包信息")
        SystemdConnection.call(
            Methods.SystemdMdmInstall,
            MdmInstallParams(
                path = publicApk.absolutePath,
                packageName = archive.packageName,
                versionCode = archive.longVersionCode,
            ),
        )
        if (!publicApk.delete()) {
            Log.w(TAG, "could not remove ${publicApk.absolutePath}")
        }
    }

    /** Refreshes the ROM app whitelist after both MDM databases have been written. */
    fun refreshWhitelist() {
        val intent = Intent(Endpoints.ACTION_REFRESH_SERVICE_DATA)
            .setComponent(ComponentName(Endpoints.MDM_SERVICE_PACKAGE, REFRESH_RECEIVER_CLASS))
            .putExtra("isOnlyWhiteList", true)
            .putExtra("syncApplist", 1)
            .putExtra("serviceSyncWhiteUrl", true)
        context.sendBroadcast(intent)
    }

    private fun publish(apk: File, md5: String): File = try {
        publishInternal(apk, md5)
    } catch (failure: RpcException) {
        throw failure
    } catch (failure: Exception) {
        throw RpcException(ErrorCode.IO_ERROR, "无法公开 APK: ${failure.message}", failure)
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
            } catch (failure: Exception) {
                // Re-copy below.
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
        const val REFRESH_RECEIVER_CLASS = "com.iflytek.mdmservice.receiver.MdmRefeshServiceData"
    }
}
