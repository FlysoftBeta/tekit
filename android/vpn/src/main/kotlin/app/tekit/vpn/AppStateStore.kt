package app.tekit.vpn

import android.content.Context
import android.util.AtomicFile
import app.tekit.protocol.AppConfig
import app.tekit.protocol.WireJson
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable

/**
 * The App's single persistent state: the product configuration and the packages tekit installed.
 * It lives in device-protected storage because the VPN service reads the configuration before the
 * user unlocks the device.
 */
@Serializable
data class AppState(
    val version: Int = VERSION,
    /** Null until the App adopts the installer-provided configuration or the user saves settings. */
    val config: AppConfig? = null,
    /** Package names installed by tekit; PackageManager is the authority on whether they exist. */
    val managedApps: List<String> = emptyList(),
) {
    companion object {
        const val VERSION = 1
    }
}

/**
 * Owns `files/app-state.json`. Every read-modify-write happens under one lock so a settings save
 * cannot drop a managed-app update (or the reverse).
 */
class AppStateStore(context: Context) {
    private val storage = context.createDeviceProtectedStorageContext()
    private val file = storage.filesDir.resolve(FILE)

    fun read(): AppState? {
        synchronized(LOCK) {
            if (!file.isFile) return null
            val text = try {
                file.readText()
            } catch (failure: IOException) {
                throw IllegalStateException("could not read $file", failure)
            }
            val state = try {
                WireJson.json.decodeFromString(AppState.serializer(), text)
            } catch (failure: SerializationException) {
                throw IllegalStateException("corrupt App state", failure)
            }
            if (state.version != AppState.VERSION) {
                throw IllegalStateException("unsupported App state version ${state.version}")
            }
            return state
        }
    }

    /** Reads the current state, applies [transform] and persists the result atomically. */
    fun update(transform: (AppState) -> AppState): AppState {
        synchronized(LOCK) {
            val updated = transform(read() ?: AppState()).copy(version = AppState.VERSION)
            write(updated)
            return updated
        }
    }

    private fun write(state: AppState) {
        val text = WireJson.json.encodeToString(AppState.serializer(), state) + "\n"
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(text.toByteArray())
            atomic.finishWrite(stream)
        } catch (failure: IOException) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    companion object {
        private const val FILE = "app-state.json"

        /** Process-wide lock: the VPN and the App may hold different store instances. */
        private val LOCK = Any()

        /** Directory of APKs the MITM serves; the file name is the APK MD5. */
        fun apkDir(context: Context): File =
            context.createDeviceProtectedStorageContext().filesDir.resolve("apps")
    }
}
