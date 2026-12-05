package app.tekit.daemon.core

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException

/** Reads release files below the deployment directory; every daemon role may read them directly. */
internal object Release {
    fun manifest(): ReleaseManifest? = manifestAt(Endpoints.CURRENT_DIR)

    /** The `version.json` of a release directory (`current/`, `staging/current`, `previous/`). */
    fun manifestAt(directory: String): ReleaseManifest? {
        val file = File(directory, "version.json")
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.describe()}", failure)
        }
        return ManifestCodec.decode(text)
    }

    fun manifestOrThrow(): ReleaseManifest =
        manifest() ?: throw RpcException(ErrorCode.NOT_FOUND, "${Endpoints.VERSION_PATH} is missing")

    fun currentApkSize(): Long = File(Endpoints.CURRENT_APK).length()
}
