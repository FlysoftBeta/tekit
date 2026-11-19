package app.tekit.server

import app.tekit.protocol.DownloadConfig
import app.tekit.protocol.MitmConfig
import app.tekit.protocol.WireJson
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

@Serializable
internal data class ServerConfig(
    val version: Int,
    val publicUrl: String,
    val adminToken: String,
    val selfPackage: String,
    val download: DownloadConfig,
    val vpnPackages: List<String>,
    val mitm: MitmConfig,
) {
    companion object {
        const val VERSION = 1
    }
}

private val secureRandom = SecureRandom()

internal fun randomToken(): String {
    val bytes = ByteArray(24)
    secureRandom.nextBytes(bytes)
    return toHex(bytes)
}

/** Loads `<dataDir>/config.json`, generating a template on the first start. */
internal fun loadOrCreateConfig(dataDir: Path, publicUrl: String): ServerConfig {
    val path = dataDir.resolve("config.json")
    if (!Files.exists(path)) {
        val template = ServerConfig(
            version = ServerConfig.VERSION,
            publicUrl = publicUrl,
            adminToken = randomToken(),
            selfPackage = "app.tekit",
            download = DownloadConfig("https", "api.changyan.com", "/tekit/apk/"),
            vpnPackages = listOf("com.iflytek.mdmstore", "com.iflytek.mdmservice"),
            mitm = MitmConfig(emptyList()),
        )
        writeAtomically(path, WireJson.json.encodeToString(ServerConfig.serializer(), template) + "\n")
        println("created ${path.toAbsolutePath()}")
        println("admin token: ${template.adminToken}")
        return template
    }

    val config = try {
        WireJson.json.decodeFromString(ServerConfig.serializer(), Files.readString(path))
    } catch (e: SerializationException) {
        throw IllegalArgumentException("invalid $path: ${e.message}")
    }
    validateConfig(config, path)
    return config
}

private fun validateConfig(config: ServerConfig, path: Path) {
    require(config.version == ServerConfig.VERSION) {
        "$path: unsupported version ${config.version}, expected ${ServerConfig.VERSION}"
    }
    require(config.publicUrl.isNotBlank()) { "$path: publicUrl is empty" }
    require(config.adminToken.isNotBlank()) { "$path: adminToken is empty" }
    require(config.selfPackage.isNotBlank()) { "$path: selfPackage is empty" }
    require(config.download.scheme.isNotBlank()) { "$path: download.scheme is empty" }
    require(config.download.host.isNotBlank()) { "$path: download.host is empty" }
    require(config.vpnPackages.all { it.isNotBlank() }) { "$path: vpnPackages contains an empty entry" }
}
