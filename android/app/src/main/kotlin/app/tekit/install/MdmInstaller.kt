package app.tekit.install

import android.content.Context
import android.util.Log
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.SystemdConnection
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stages the APKs of one package (base first, then splits) on shared storage and asks teksystemd to
 * write the MDM row and install them in one session. Uninstall goes through PackageManager in teksystemd; every OEM broadcast
 * is sent by teksystemd.
 */
internal class MdmInstaller(private val context: Context) {
    suspend fun install(apks: List<File>, app: MdmApp, md5: String) = withContext(Dispatchers.IO) {
        val published = mutableListOf<File>()
        try {
            apks.forEachIndexed { index, apk ->
                published += publish(apk, if (index == 0) "$md5.apk" else "$md5.split$index.apk")
            }
            SystemdConnection.call(
                Methods.SystemdMdmInstall,
                MdmInstallParams(app = app, paths = published.map { it.absolutePath }),
            )
        } finally {
            // The binder call returns once teksystemd committed the session (it streamed the files
            // before), or once teksystemd is gone; either way nothing reads the files any more.
            for (file in published) {
                if (!file.delete()) Log.w(TAG, "could not remove ${file.absolutePath}")
            }
        }
    }

    private fun publish(apk: File, name: String): File = try {
        publishInternal(apk, name)
    } catch (failure: RpcException) {
        throw failure
    } catch (failure: Exception) {
        throw RpcException(ErrorCode.IO_ERROR, "无法公开 APK: ${failure.describe()}", failure)
    }

    private fun publishInternal(apk: File, name: String): File {
        val external = context.getExternalFilesDir(null)
            ?: throw RpcException(ErrorCode.IO_ERROR, "外部存储不可用")
        val directory = File(external, "tekit")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw RpcException(ErrorCode.IO_ERROR, "无法创建 ${directory.absolutePath}")
        }
        val target = File(directory, name)
        val temp = File(directory, "$name.tmp")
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
