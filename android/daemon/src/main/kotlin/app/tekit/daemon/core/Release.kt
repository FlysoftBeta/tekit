package app.tekit.daemon.core

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException

/** Reads the active release's files below `current/`; every daemon role may read them directly. */
internal object Release {
    fun manifest(): ReleaseManifest? {
        val file = File(Endpoints.VERSION_PATH)
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.path}: ${failure.message}", failure)
        }
        return StateRecords.decodeManifest(text)
    }

    fun manifestOrThrow(): ReleaseManifest =
        manifest() ?: throw RpcException(ErrorCode.NOT_FOUND, "${Endpoints.VERSION_PATH} is missing")

    fun currentApkSize(): Long = File(Endpoints.CURRENT_APK).length()
}
