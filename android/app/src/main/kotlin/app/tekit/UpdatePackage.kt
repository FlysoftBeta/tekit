package app.tekit

import android.content.Context
import android.content.pm.PackageManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.UploadLimits
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import com.github.luben.zstd.ZstdInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.serialization.SerializationException
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

/** The verified contents of one update package, already unpacked into a staging directory. */
internal data class ExtractedUpdate(
    val versionCode: Int,
    val versionName: String,
    val directory: File,
)

/**
 * Unpacks a `tekit-update.tar.zst` in the App process. The daemon cannot read App-private files,
 * so the App verifies the manifest and streams `tekit.apk` and `version.json` over the update RPC instead.
 *
 * Package layout: `tekit/current/{tekit.apk, tekrootd, teksystemd, version.json}`. Anything else is
 * rejected, which also rejects path traversal and unexpected binaries.
 */
internal object UpdatePackage {
    private const val ROOT = "tekit/current/"
    private const val DIRECTORY = "update/extracted"

    private val NAMES = listOf("tekit.apk", "tekrootd", "teksystemd", "version.json")

    /** The files the daemon takes; the others stay in the package for the installer. */
    private val UPLOADED = listOf("tekit.apk", "version.json")
    private val FILE_NAME = Regex(""".*\.tar\.zst(\.\d{3})?""", RegexOption.IGNORE_CASE)

    /** A whole package (`*.tar.zst`) or one of its volumes (`*.tar.zst.001`, ...). */
    fun isPackageFile(name: String): Boolean = FILE_NAME.matches(name)

    /**
     * Blocking; call on an IO dispatcher. Returns the verified manifest and the extracted files.
     * [nextVolume] is called on this thread when [file] is one volume of a split package; it
     * returns the requested volume or throws to cancel.
     */
    fun extract(context: Context, file: File, nextVolume: (number: Int) -> File): ExtractedUpdate {
        val directory = context.createDeviceProtectedStorageContext().filesDir.resolve(DIRECTORY)
        directory.deleteRecursively()
        if (!directory.mkdirs()) {
            throw RpcException(ErrorCode.IO_ERROR, "无法创建更新解压目录")
        }
        val input = try {
            VolumeInputStream(file, nextVolume)
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "无法读取更新文件: ${failure.describe()}", failure)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "无法读取更新文件: ${failure.describe()}", failure)
        }
        input.use { unpack(it, directory) }
        val missing = NAMES.filter { File(directory, it).length() <= 0L }
        if (missing.isNotEmpty()) {
            throw RpcException(ErrorCode.PROTOCOL, "更新包缺少文件: ${missing.joinToString()}")
        }
        val manifest = readManifest(File(directory, "version.json"))
        val installed = installedVersionCode(context)
        if (manifest.versionCode < installed) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "更新包版本 ${manifest.versionCode} 低于已安装版本 $installed",
            )
        }
        return ExtractedUpdate(manifest.versionCode, manifest.versionName, directory)
    }

    /** Unpacks the allowed files of the `tar.zst` stream [input] into [directory]. */
    fun unpack(input: InputStream, directory: File) {
        try {
            ZstdInputStream(input).use { zstd ->
                TarArchiveInputStream(zstd).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val name = entryName(entry.name)
                            ?: throw RpcException(
                                ErrorCode.PROTOCOL,
                                "更新包包含不允许的文件: ${entry.name}",
                            )
                        writeEntry(tar, File(directory, name), entry.size)
                    }
                }
            }
        } catch (failure: RpcException) {
            throw failure
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "无法解压更新包: ${failure.describe()}", failure)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "无法读取分卷: ${failure.describe()}", failure)
        } catch (failure: LinkageError) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "当前构建缺少可用的 zstd 解压库: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.PROTOCOL, "更新包格式错误: ${failure.describe()}", failure)
        }
    }

    /** The files the daemon installs from, in upload order. */
    fun files(directory: File): List<Pair<String, File>> = UPLOADED.map { it to File(directory, it) }

    /** Null when the entry is not one of the four allowed files. */
    private fun entryName(raw: String): String? {
        val name = raw.removePrefix("./")
        if (name.startsWith('/') || name.contains("..") || name.contains('\\')) return null
        if (!name.startsWith(ROOT)) return null
        val file = name.removePrefix(ROOT)
        return file.takeIf { it in NAMES }
    }

    private fun writeEntry(input: InputStream, target: File, declaredSize: Long) {
        if (declaredSize > UploadLimits.MAX_UPDATE_FILE_BYTES) {
            throw RpcException(ErrorCode.PROTOCOL, "更新包文件过大: ${target.name}")
        }
        var total = 0L
        target.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > UploadLimits.MAX_UPDATE_FILE_BYTES) {
                    throw RpcException(ErrorCode.PROTOCOL, "更新包文件过大: ${target.name}")
                }
                output.write(buffer, 0, read)
            }
        }
    }

    private fun readManifest(file: File): ReleaseManifest = try {
        WireJson.json.decodeFromString(ReleaseManifest.serializer(), file.readText())
    } catch (failure: SerializationException) {
        throw RpcException(ErrorCode.PROTOCOL, "version.json 无效: ${failure.describe()}", failure)
    } catch (failure: IllegalArgumentException) {
        throw RpcException(ErrorCode.PROTOCOL, "version.json 无效: ${failure.describe()}", failure)
    } catch (failure: IOException) {
        throw RpcException(ErrorCode.IO_ERROR, "无法读取 version.json: ${failure.describe()}", failure)
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(context: Context): Int = try {
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()
    } catch (failure: PackageManager.NameNotFoundException) {
        0
    }
}
