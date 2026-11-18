package app.tekit.vpn

import android.content.Context
import app.tekit.mihomo.MihomoCore
import java.io.File
import java.nio.file.Files

class ProfileStore(context: Context) {
    val homeDir: File = context.filesDir.resolve("mihomo")
    private val profile = homeDir.resolve("profile.yaml")

    fun read(): String = profile.readTextIfPresent() ?: "proxies: []\nrules:\n  - MATCH,DIRECT\n"

    fun save(text: String): String? {
        Files.createDirectories(homeDir.toPath())
        val error = MihomoCore.validate(homeDir.absolutePath, text)
        if (error != null) return error
        profile.writeAtomically(text)
        return null
    }
}
