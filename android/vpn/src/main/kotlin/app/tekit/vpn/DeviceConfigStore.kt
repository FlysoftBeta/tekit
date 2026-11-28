package app.tekit.vpn

import android.content.Context
import app.tekit.protocol.AppConfig
import app.tekit.protocol.WireJson
import java.io.File
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * The App configuration after bootstrap. Owned by the App and read by the VPN service, including
 * before the user unlocks the device, so it lives in device-protected storage.
 */
class DeviceConfigStore(context: Context) {
    private val storage = context.createDeviceProtectedStorageContext()
    private val file = storage.filesDir.resolve(FILE)

    fun read(): AppConfig? {
        val text = file.takeIf { it.isFile }?.readText() ?: return null
        return try {
            WireJson.json.decodeFromString(AppConfig.serializer(), text)
        } catch (error: SerializationException) {
            migrate(text) ?: throw IllegalStateException("corrupt device config", error)
        } catch (error: CharacterCodingException) {
            throw IllegalStateException("corrupt device config", error)
        }
    }

    /**
     * Pre-0.16.8 configs still carried a `mitm` section. The certificate moved into the build, so
     * dropping that one field yields a valid current config; anything else stays corrupt.
     */
    private fun migrate(text: String): AppConfig? = try {
        val root = WireJson.json.parseToJsonElement(text).jsonObject
        val migrated = JsonObject(root.filterKeys { it != "mitm" })
        val config = WireJson.json.decodeFromJsonElement(AppConfig.serializer(), migrated)
        save(config)
        config
    } catch (failure: IllegalArgumentException) {
        null
    } catch (failure: SerializationException) {
        null
    }

    fun save(config: AppConfig) {
        file.writeAtomically(WireJson.json.encodeToString(AppConfig.serializer(), config) + "\n")
    }

    companion object {
        private const val FILE = "device.json"

        /** Directory of APKs the MITM serves; the file name is the APK MD5. */
        fun apkDir(context: Context): File =
            context.createDeviceProtectedStorageContext().filesDir.resolve("apps")
    }
}
