package app.tekit.vpn

import android.content.Context
import android.util.AtomicFile
import android.util.Log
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
 *
 * Releases up to 0.16.15 kept the configuration in `files/device.json` and the managed packages in
 * `files/subscriptions.json`. When `app-state.json` does not exist yet, those two files are merged
 * into it once and moved below `files/backup/`.
 */
class AppStateStore(context: Context) {
    private val directory = context.createDeviceProtectedStorageContext().filesDir
    private val file = directory.resolve(FILE)

    @Synchronized
    fun read(): AppState? {
        if (!file.isFile) return migrateSplitFiles()
        return AppStateCodec.decode(readText(file))
    }

    /** Reads the current state, applies [transform] and persists the result atomically. */
    @Synchronized
    fun update(transform: (AppState) -> AppState): AppState {
        val updated = transform(read() ?: AppState()).copy(version = AppState.VERSION)
        write(updated)
        return updated
    }

    private fun migrateSplitFiles(): AppState? {
        val legacy = LEGACY_FILES.map { directory.resolve(it) }.filter { it.isFile }
        if (legacy.isEmpty()) return null
        val device = directory.resolve(LEGACY_DEVICE).takeIf { it.isFile }?.let(::readText)
        val subscriptions = directory.resolve(LEGACY_SUBSCRIPTIONS).takeIf { it.isFile }?.let(::readText)
        val state = AppStateCodec.mergeSplitFiles(device, subscriptions)
        write(state)
        val backup = directory.resolve(BACKUP_DIRECTORY)
        if (!backup.isDirectory && !backup.mkdirs()) {
            throw IllegalStateException("could not create $backup")
        }
        for (source in legacy) {
            if (!source.renameTo(backup.resolve(source.name))) {
                throw IllegalStateException("could not move $source into $backup")
            }
        }
        Log.i(TAG, "Merged ${legacy.joinToString { it.name }} into $FILE")
        return state
    }

    private fun write(state: AppState) {
        val text = AppStateCodec.encode(state)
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

    private fun readText(source: File): String = try {
        source.readText()
    } catch (failure: IOException) {
        throw IllegalStateException("could not read $source", failure)
    }

    companion object {
        private const val TAG = "AppStateStore"
        private const val FILE = "app-state.json"
        private const val LEGACY_DEVICE = "device.json"
        private const val LEGACY_SUBSCRIPTIONS = "subscriptions.json"
        private val LEGACY_FILES = listOf(LEGACY_DEVICE, LEGACY_SUBSCRIPTIONS)
        private const val BACKUP_DIRECTORY = "backup"

        /** Directory of APKs the MITM serves; the file name is the APK MD5. */
        fun apkDir(context: Context): File =
            context.createDeviceProtectedStorageContext().filesDir.resolve("apps")
    }
}

/** Strict encoding of [AppState] and the one-time merge of the split 0.16.15 files. */
internal object AppStateCodec {
    /** `files/subscriptions.json` of 0.16.15. */
    @Serializable
    private data class SubscriptionRecord(val version: Int, val packages: List<String>)

    private const val SUBSCRIPTION_VERSION = 1

    fun encode(state: AppState): String = WireJson.json.encodeToString(AppState.serializer(), state) + "\n"

    fun decode(text: String): AppState {
        val state = try {
            WireJson.json.decodeFromString(AppState.serializer(), text)
        } catch (failure: SerializationException) {
            throw IllegalStateException("corrupt App state", failure)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("corrupt App state", failure)
        }
        if (state.version != AppState.VERSION) {
            throw IllegalStateException("unsupported App state version ${state.version}")
        }
        return state
    }

    fun mergeSplitFiles(deviceText: String?, subscriptionsText: String?): AppState {
        val config = deviceText?.let { text ->
            try {
                WireJson.json.decodeFromString(AppConfig.serializer(), text)
            } catch (failure: SerializationException) {
                throw IllegalStateException("corrupt device.json", failure)
            } catch (failure: IllegalArgumentException) {
                throw IllegalStateException("corrupt device.json", failure)
            }
        }
        val packages = subscriptionsText?.let { text ->
            val record = try {
                WireJson.json.decodeFromString(SubscriptionRecord.serializer(), text)
            } catch (failure: SerializationException) {
                throw IllegalStateException("corrupt subscriptions.json", failure)
            } catch (failure: IllegalArgumentException) {
                throw IllegalStateException("corrupt subscriptions.json", failure)
            }
            if (record.version != SUBSCRIPTION_VERSION) {
                throw IllegalStateException("unsupported subscriptions.json version ${record.version}")
            }
            record.packages
        }.orEmpty()
        return AppState(
            config = config,
            managedApps = packages.filter { it.isNotBlank() }.distinct().sorted(),
        )
    }
}
