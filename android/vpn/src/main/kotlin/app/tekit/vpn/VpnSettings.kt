package app.tekit.vpn

import android.content.Context
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
data class VpnSettings(val version: Int, val mode: AppFilterMode, val packages: List<String>)

enum class AppFilterMode { ALL, ALLOW, DISALLOW }

class VpnSettingsStore(context: Context) {
    private val file = context.filesDir.resolve("vpn/settings.json")

    fun read(): VpnSettings {
        val settings = try {
            val text = file.readTextIfPresent() ?: return VpnSettings(VERSION, AppFilterMode.ALL, emptyList())
            Json.decodeFromString<VpnSettings>(text)
        } catch (error: SerializationException) {
            throw IllegalStateException(CORRUPT, error)
        } catch (error: CharacterCodingException) {
            throw IllegalStateException(CORRUPT, error)
        }
        checkVersion(settings)
        return settings
    }

    fun save(settings: VpnSettings) {
        checkVersion(settings)
        file.writeAtomically(Json.encodeToString(settings))
    }

    private fun checkVersion(settings: VpnSettings) {
        check(settings.version == VERSION) { CORRUPT }
    }

    private companion object {
        const val VERSION = 1
        const val CORRUPT = "corrupt vpn settings"
    }
}
