package app.tekit.vpn

import android.content.Context
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.WireJson
import java.io.File
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException

/**
 * The device configuration after bootstrap or after the App registered this device with the
 * server. Owned by the App, read by the VPN service so Always-on can come up without the UI.
 */
class DeviceConfigStore(context: Context) {
    private val file = context.filesDir.resolve("device.json")

    fun read(): DeviceConfig? {
        val text = file.takeIf { it.isFile }?.readText() ?: return null
        return try {
            WireJson.json.decodeFromString(DeviceConfig.serializer(), text)
        } catch (error: SerializationException) {
            throw IllegalStateException("corrupt device config", error)
        } catch (error: CharacterCodingException) {
            throw IllegalStateException("corrupt device config", error)
        }
    }

    fun save(config: DeviceConfig) {
        file.writeAtomically(WireJson.json.encodeToString(DeviceConfig.serializer(), config) + "\n")
    }

    fun clear() {
        file.delete()
    }

    companion object {
        /** Directory of APKs the MITM serves; the file name is the APK MD5. */
        fun apkDir(context: Context): File = context.filesDir.resolve("apps")
    }
}
