package app.tekit.daemon.eng

import app.tekit.protocol.BootstrapConfig
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import kotlinx.serialization.SerializationException

internal object EngBootstrapConfig {
    fun read(): BootstrapConfig {
        val path = Paths.get(Endpoints.BOOTSTRAP_CONFIG_PATH)
        if (!Files.exists(path)) {
            throw RpcException(ErrorCode.NOT_FOUND, "bootstrap config is not present")
        }
        val text = try {
            String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "could not read ${Endpoints.BOOTSTRAP_CONFIG_PATH}: ${failure.message}",
                failure,
            )
        }
        val config = try {
            WireJson.json.decodeFromString(BootstrapConfig.serializer(), text)
        } catch (failure: SerializationException) {
            throw RpcException(ErrorCode.INTERNAL, "invalid bootstrap config: ${failure.message}", failure)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.INTERNAL, "invalid bootstrap config: ${failure.message}", failure)
        }
        if (config.version != BootstrapConfig.VERSION) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "unsupported bootstrap config version ${config.version}, expected ${BootstrapConfig.VERSION}",
            )
        }
        return config
    }
}
