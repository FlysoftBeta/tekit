package app.tekit.daemon.systemd

import app.tekit.protocol.BootstrapConfig
import app.tekit.protocol.BootstrapStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Bootstrap configuration and status. The installer writes the configuration; teksystemd owns the
 * status file and writes it through the file helper because uid 1000 cannot write the directory.
 */
internal class BootstrapStore(private val rootd: RootdLink) {
    private val mutableStatus = MutableStateFlow(readStatus())
    val status: StateFlow<BootstrapStatus?> = mutableStatus.asStateFlow()

    fun readConfig(): BootstrapConfig? {
        val file = File(Endpoints.BOOTSTRAP_CONFIG_PATH)
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not read ${file.absolutePath}", failure)
        }
        val config = try {
            WireJson.json.decodeFromString(BootstrapConfig.serializer(), text)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.INTERNAL, "invalid bootstrap config: ${failure.message}", failure)
        }
        if (config.version != BootstrapConfig.VERSION) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "unsupported bootstrap config version ${config.version}, expected ${BootstrapConfig.VERSION}",
            )
        }
        if (config.selfApp.packageName != Endpoints.APP_PACKAGE) {
            throw RpcException(ErrorCode.BAD_REQUEST, "bootstrap config self package is not ${Endpoints.APP_PACKAGE}")
        }
        return config
    }

    fun readStatus(): BootstrapStatus? {
        val file = File(Endpoints.STATE_PATH)
        if (!file.isFile) return null
        return try {
            WireJson.json.decodeFromString(BootstrapStatus.serializer(), file.readText())
        } catch (failure: Exception) {
            null
        }
    }

    fun currentManifest(): ReleaseManifest? {
        val file = File(Endpoints.VERSION_PATH)
        if (!file.isFile) return null
        return try {
            WireJson.json.decodeFromString(ReleaseManifest.serializer(), file.readText())
        } catch (failure: Exception) {
            null
        }
    }

    suspend fun writeStatus(status: BootstrapStatus) {
        val text = WireJson.json.encodeToString(BootstrapStatus.serializer(), status) + "\n"
        writeFile(Endpoints.STATE_PATH, text)
        mutableStatus.value = status
    }

    suspend fun writeFile(path: String, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        rootd.withClient { client ->
            try {
                // A single state file is small; one write is enough.
                client.fileWrite(path, offset = 0, truncate = true, data = bytes)
            } catch (failure: RpcException) {
                throw RpcException(ErrorCode.IO_ERROR, "could not write $path: ${failure.message}", failure)
            }
        }
    }
}
