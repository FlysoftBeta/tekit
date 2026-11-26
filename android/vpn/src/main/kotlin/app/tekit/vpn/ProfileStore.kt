package app.tekit.vpn

import android.content.Context
import java.io.File

/**
 * The mihomo home directory and profile. The VPN service reads them before the user unlocks the
 * device, so they live in device-protected storage.
 */
class ProfileStore(context: Context) {
    private val storage = context.createDeviceProtectedStorageContext()
    val homeDir: File = storage.filesDir.resolve("mihomo")
    private val profile = homeDir.resolve(PROFILE)

    fun read(): String = profile.readTextIfPresent() ?: "proxies: []\nrules:\n  - MATCH,DIRECT\n"

    private companion object {
        const val PROFILE = "profile.yaml"
    }
}
