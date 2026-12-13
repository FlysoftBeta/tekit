package app.tekit.vpn

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * The mihomo home directory and profile. The VPN service reads them before the user unlocks the
 * device, so the Context constructor resolves the device-protected files directory.
 */
class ProfileStore(val homeDir: File) {
    constructor(context: Context) : this(
        context.createDeviceProtectedStorageContext().filesDir.resolve(MIHOMO_DIR),
    )

    val profileFile: File get() = File(homeDir, PROFILE)

    /** The external UI directory; empty until the metacubexd assets are packaged. */
    val uiDir: File get() = File(homeDir, UI_DIR)

    /** Creates the home and UI directories. */
    fun prepare() {
        Files.createDirectories(homeDir.toPath())
        Files.createDirectories(uiDir.toPath())
    }

    /** The profile text; the built-in default while the device has none. */
    fun read(): String = try {
        Files.newBufferedReader(profileFile.toPath()).use { it.readText() }
    } catch (_: NoSuchFileException) {
        DEFAULT_PROFILE
    }

    /** Replaces the profile in one atomic rename, so mihomo never reads a half-written file. */
    fun write(profile: String) {
        Files.createDirectories(homeDir.toPath())
        val temporary = Files.createTempFile(homeDir.toPath(), "$PROFILE.", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(profile.toByteArray())
                output.fd.sync()
            }
            Files.move(temporary, profileFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    companion object {
        const val PROFILE = "profile.yaml"
        const val DEFAULT_PROFILE = "proxies: []\nrules:\n  - MATCH,DIRECT\n"

        private const val MIHOMO_DIR = "mihomo"
        private const val UI_DIR = "ui"
    }
}
