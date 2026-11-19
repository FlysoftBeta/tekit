package app.tekit.server

import app.tekit.protocol.Catalog
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.DeviceInfo
import app.tekit.protocol.DeviceRegistration
import app.tekit.protocol.RegisterDeviceParams
import app.tekit.protocol.WireJson
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

@Serializable
internal data class StoredApp(
    val appId: Int,
    val name: String,
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val rating: Int,
    val signature: String,
    val md5: String,
)

@Serializable
internal data class StoredDevice(
    val info: DeviceInfo,
    val token: String,
    val config: DeviceConfig?,
)

@Serializable
internal data class CatalogFile(val packages: Map<String, List<StoredApp>>)

@Serializable
internal data class DeviceSummary(
    val serial: String,
    val model: String,
    val manufacturer: String,
    val sdkInt: Int,
    val token: String,
    val config: DeviceConfig?,
)

internal data class AppMetadata(
    val appId: Int,
    val name: String,
    val versionCode: Int,
    val versionName: String,
    val rating: Int,
    val signature: String,
)

/**
 * The data directory is the only state: `catalog.json`, `apps/<pkg>/<versionCode>.apk` and
 * `devices/<serial>.json`. Everything is kept in memory after [ServerStore] is created and every
 * mutation rewrites the affected file atomically.
 */
internal class ServerStore(private val dataDir: Path) {
    private val appsDir = dataDir.resolve("apps")
    private val devicesDir = dataDir.resolve("devices")
    private val catalogPath = dataDir.resolve("catalog.json")

    private val lock = Any()
    private val packages = mutableMapOf<String, MutableMap<Int, StoredApp>>()
    private val devices = mutableMapOf<String, StoredDevice>()
    private val serialByToken = mutableMapOf<String, String>()

    init {
        Files.createDirectories(appsDir)
        Files.createDirectories(devicesDir)
        loadCatalog()
        loadDevices()
    }

    private fun loadCatalog() {
        if (!Files.exists(catalogPath)) return
        val file = try {
            WireJson.json.decodeFromString(CatalogFile.serializer(), Files.readString(catalogPath))
        } catch (e: SerializationException) {
            throw IllegalArgumentException("invalid $catalogPath: ${e.message}")
        }
        for ((packageName, versions) in file.packages) {
            packages[packageName] = versions.associateBy { it.versionCode }.toMutableMap()
        }
    }

    private fun loadDevices() {
        Files.newDirectoryStream(devicesDir, "*.json").use { paths ->
            for (path in paths) {
                val device = try {
                    WireJson.json.decodeFromString(StoredDevice.serializer(), Files.readString(path))
                } catch (e: SerializationException) {
                    throw IllegalArgumentException("invalid $path: ${e.message}")
                }
                val serial = device.info.serial
                require(devices.put(serial, device) == null) { "$path: duplicate device $serial" }
                require(serialByToken.put(device.token, serial) == null) { "$path: duplicate device token" }
            }
        }
    }

    /** The highest version of [packageName], or null when the package is unknown. */
    fun latest(packageName: String): StoredApp? = synchronized(lock) {
        packages[packageName]?.values?.maxByOrNull { it.versionCode }
    }

    /** Highest version of every package, ordered by package name. */
    fun catalog(): Catalog = synchronized(lock) {
        val apps = packages.entries
            .mapNotNull { (packageName, versions) ->
                versions.values.maxByOrNull { it.versionCode }?.let { toCatalogApp(packageName, it) }
            }
            .sortedBy { it.packageName }
        Catalog(apps)
    }

    fun apkPath(packageName: String, versionCode: Int): Path = appsDir.resolve(packageName).resolve("$versionCode.apk")

    /** Streams [body] to disk and registers the version; returns the resulting catalog entry. */
    fun upload(packageName: String, metadata: AppMetadata, body: InputStream): CatalogApp {
        val directory = appsDir.resolve(packageName)
        Files.createDirectories(directory)
        val tmp = Files.createTempFile(directory, "${metadata.versionCode}-", ".apk.tmp")
        val digest = MessageDigest.getInstance("MD5")
        var size = 0L
        try {
            Files.newOutputStream(tmp).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = body.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    size += read
                }
            }
            if (size == 0L) throw HttpError(400, "BAD_REQUEST", "APK body is empty")
            val app = StoredApp(
                appId = metadata.appId,
                name = metadata.name,
                versionCode = metadata.versionCode,
                versionName = metadata.versionName,
                size = size,
                rating = metadata.rating,
                signature = metadata.signature,
                md5 = toHex(digest.digest()),
            )
            synchronized(lock) {
                Files.move(
                    tmp,
                    apkPath(packageName, metadata.versionCode),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                packages.getOrPut(packageName) { mutableMapOf() }[metadata.versionCode] = app
                saveCatalog()
            }
            return toCatalogApp(packageName, app)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** Deletes every version of [packageName]; false when the package is unknown. */
    fun deletePackage(packageName: String): Boolean {
        synchronized(lock) {
            if (packages.remove(packageName) == null) return false
            saveCatalog()
        }
        val directory = appsDir.resolve(packageName)
        if (Files.exists(directory)) {
            val paths = Files.walk(directory)
            try {
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            } finally {
                paths.close()
            }
        }
        return true
    }

    /** Registering an existing serial returns the token it got first. */
    fun register(params: RegisterDeviceParams, serverUrl: String): DeviceRegistration {
        synchronized(lock) {
            devices[params.serial]?.let { existing ->
                return DeviceRegistration(existing.info.serial, existing.token, serverUrl)
            }
            val device = StoredDevice(
                info = DeviceInfo(params.serial, params.model, params.manufacturer, params.sdkInt),
                token = randomToken(),
                config = null,
            )
            devices[params.serial] = device
            serialByToken[device.token] = params.serial
            saveDevice(device)
            return DeviceRegistration(device.info.serial, device.token, serverUrl)
        }
    }

    fun deviceByToken(token: String): StoredDevice? = synchronized(lock) {
        serialByToken[token]?.let { devices[it] }
    }

    fun device(serial: String): StoredDevice? = synchronized(lock) { devices[serial] }

    fun devices(): List<DeviceSummary> = synchronized(lock) {
        devices.values
            .sortedBy { it.info.serial }
            .map { device ->
                DeviceSummary(
                    serial = device.info.serial,
                    model = device.info.model,
                    manufacturer = device.info.manufacturer,
                    sdkInt = device.info.sdkInt,
                    token = device.token,
                    config = device.config,
                )
            }
    }

    fun setDeviceConfig(serial: String, config: DeviceConfig): Boolean {
        synchronized(lock) {
            val device = devices[serial] ?: return false
            val updated = device.copy(config = config)
            devices[serial] = updated
            saveDevice(updated)
            return true
        }
    }

    fun deleteDevice(serial: String): Boolean {
        synchronized(lock) {
            val device = devices.remove(serial) ?: return false
            serialByToken.remove(device.token)
            Files.deleteIfExists(devicePath(serial))
            return true
        }
    }

    private fun saveCatalog() {
        val file = CatalogFile(packages.mapValues { (_, versions) -> versions.values.sortedBy { it.versionCode } })
        writeAtomically(catalogPath, WireJson.json.encodeToString(CatalogFile.serializer(), file) + "\n")
    }

    private fun saveDevice(device: StoredDevice) {
        writeAtomically(devicePath(device.info.serial), WireJson.json.encodeToString(StoredDevice.serializer(), device) + "\n")
    }

    private fun devicePath(serial: String): Path = devicesDir.resolve("$serial.json")

    private fun toCatalogApp(packageName: String, app: StoredApp): CatalogApp = CatalogApp(
        appId = app.appId,
        name = app.name,
        packageName = packageName,
        versionCode = app.versionCode,
        versionName = app.versionName,
        size = app.size,
        rating = app.rating,
        signature = app.signature,
        md5 = app.md5,
    )
}
