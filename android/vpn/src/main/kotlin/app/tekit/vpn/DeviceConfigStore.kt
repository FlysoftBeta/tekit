package app.tekit.vpn

import android.content.Context
import app.tekit.protocol.AppConfig
import app.tekit.protocol.WireJson
import java.io.File
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException

/** The App configuration after bootstrap. Owned by the App and read by the VPN service. */
class DeviceConfigStore(context: Context) {
    private val file = context.filesDir.resolve("device.json")

    fun read(): AppConfig? {
        val text = file.takeIf { it.isFile }?.readText() ?: return null
        return try {
            WireJson.json.decodeFromString(AppConfig.serializer(), text)
        } catch (error: SerializationException) {
            throw IllegalStateException("corrupt device config", error)
        } catch (error: CharacterCodingException) {
            throw IllegalStateException("corrupt device config", error)
        }
    }

    fun save(config: AppConfig) {
        file.writeAtomically(WireJson.json.encodeToString(AppConfig.serializer(), config) + "\n")
    }

    fun clear() {
        file.delete()
    }

    companion object {
        /** Directory of APKs the MITM serves; the file name is the APK MD5. */
        fun apkDir(context: Context): File = context.filesDir.resolve("apps")
    }
}
