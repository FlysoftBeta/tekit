package app.tekit.vpn

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import app.tekit.protocol.AppConfig
import app.tekit.protocol.RecordFormat
import app.tekit.protocol.RpcException
import app.tekit.protocol.StoredRecord
import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The App's single persistent state: the product configuration, the packages tekit installed and
 * the application-list blocklist.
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
    /** Packages whose application-list changes start unselected in the review, sorted. */
    val appListBlocklist: List<String> = emptyList(),
    /**
     * Packages tekit owns (or is installing) a row for in the OEM MDM databases: a superset of
     * [managedApps] that also covers in-flight and not-yet-reconciled installs. It is written before
     * an install writes the row, so a crash leaves the row for the next startup reconcile to clean
     * up; reconcile deletes rows in this set that are no longer managed and then collapses it to
     * [managedApps]. `app.tekit` is never listed here: its row is asserted separately and never
     * deleted.
     */
    val mdmScope: List<String> = emptyList(),
    /** Display density without an override, as teksystemd measured it; null until the first one. */
    val displayBaseDensity: Int? = null,
    /**
     * Installs that started and have not ended with a definite answer, each also in [mdmScope]. An
     * install whose reply was lost (a timeout, the App process died) may still complete; the next
     * reconcile adopts the package into [managedApps] if it is installed at the claimed version or
     * newer, and keeps the row of a claim younger than [InstallClaim.WINDOW_MS].
     */
    val installClaims: List<InstallClaim> = emptyList(),
) {
    companion object {
        const val VERSION = 14

        /** `files/app-state.json`; versioned by the rules in `docs/upgrade.md`. */
        val FORMAT = RecordFormat(
            name = "app-state.json",
            current = VERSION,
            serializer = serializer(),
            upgrades = mapOf(
                1 to { old ->
                    JsonObject(
                        old + mapOf("version" to JsonPrimitive(2), "appListBlocklist" to JsonArray(emptyList())),
                    )
                },
                2 to { old ->
                    JsonObject(
                        old + mapOf("version" to JsonPrimitive(3), "mdmScope" to JsonArray(emptyList())),
                    )
                },
                3 to { old ->
                    val config = old["config"] as? JsonObject
                    val upgraded = if (config == null || config.containsKey("usbDebugging")) {
                        old
                    } else {
                        old + mapOf("config" to JsonObject(config + ("usbDebugging" to JsonPrimitive(false))))
                    }
                    JsonObject(upgraded + mapOf("version" to JsonPrimitive(4)))
                },
                4 to { old ->
                    JsonObject(
                        old + mapOf("version" to JsonPrimitive(5), "displayBaseDensity" to JsonNull),
                    )
                },
                5 to { old ->
                    val config = old["config"] as? JsonObject
                    val upgraded = if (config == null) {
                        old
                    } else {
                        old + ("config" to JsonObject(config - "catalogs" + ("autoActivation" to JsonPrimitive(true))))
                    }
                    JsonObject(upgraded + ("version" to JsonPrimitive(6)))
                },
                6 to { old ->
                    val config = old["config"] as? JsonObject
                    val upgraded = if (config == null) {
                        old
                    } else {
                        old + ("config" to JsonObject(config + ("findProcess" to JsonPrimitive(false))))
                    }
                    JsonObject(upgraded + ("version" to JsonPrimitive(7)))
                },
                7 to { old ->
                    JsonObject(
                        old + mapOf("version" to JsonPrimitive(8), "installClaims" to JsonArray(emptyList())),
                    )
                },
                // Version 9 adds a toggle for every intercepted endpoint; missing toggles decode as on.
                8 to { old -> JsonObject(old + ("version" to JsonPrimitive(9))) },
                9 to ::semanticSwitches,
                10 to ::deviceCapabilities,
                11 to ::logCollect,
                12 to ::logPresets,
                13 to ::blockVpnConsent,
            ),
        )

        /** Version 11 adds the device-capability switches and the always-run list to the configuration. */
        private fun deviceCapabilities(old: JsonObject): JsonObject {
            val config = old["config"] as? JsonObject
            val upgraded = if (config == null) {
                old
            } else {
                val added = mapOf(
                    "allowDocumentsUi" to JsonPrimitive(false),
                    "allowStatusBarExpand" to JsonPrimitive(false),
                    "allowBluetooth" to JsonPrimitive(false),
                    "alwaysRunApps" to JsonArray(emptyList()),
                )
                old + ("config" to JsonObject(config + added))
            }
            return JsonObject(upgraded + ("version" to JsonPrimitive(11)))
        }

        /** Version 12 adds the log collector settings, off, to the configuration. */
        private fun logCollect(old: JsonObject): JsonObject {
            val config = old["config"] as? JsonObject
            val upgraded = if (config == null) {
                old
            } else {
                val defaults = JsonObject(
                    mapOf(
                        "enabled" to JsonPrimitive(false),
                        "bootTrigger" to JsonPrimitive(false),
                        "keywords" to JsonArray(emptyList()),
                        "postTriggerSeconds" to JsonPrimitive(0),
                        "retentionDays" to JsonPrimitive(7),
                    ),
                )
                old + ("config" to JsonObject(config + ("logCollect" to defaults)))
            }
            return JsonObject(upgraded + ("version" to JsonPrimitive(12)))
        }

        /**
         * Version 13 drops `config.allowStatusBarExpand` and adds the log collector's built-in
         * triggers, all off.
         */
        private fun logPresets(old: JsonObject): JsonObject {
            val config = old["config"] as? JsonObject
            val upgraded = if (config == null) {
                old
            } else {
                val logCollect = config["logCollect"] as? JsonObject ?: JsonObject(emptyMap())
                val updated = JsonObject(logCollect + ("presets" to JsonArray(emptyList())))
                old + ("config" to JsonObject(config - "allowStatusBarExpand" + ("logCollect" to updated)))
            }
            return JsonObject(upgraded + ("version" to JsonPrimitive(13)))
        }

        /** Version 14 adds the VPN consent dialog switch, blocking it by default. */
        private fun blockVpnConsent(old: JsonObject): JsonObject {
            val config = old["config"] as? JsonObject
            val upgraded = if (config == null) {
                old
            } else {
                old + ("config" to JsonObject(config + ("blockVpnConsent" to JsonPrimitive(true))))
            }
            return JsonObject(upgraded + ("version" to JsonPrimitive(14)))
        }

        private val LOCAL_POLICY_ROUTES = listOf("teaManage", "userStrategy", "devStrategy", "wobSite", "appSite")
        private val TELEMETRY_ROUTES = listOf("insertViolationRecord", "uploadViolation", "dcpUpload")

        /**
         * Version 10 replaces the per-endpoint `config.mocks` with `blockTelemetry`, `useLocalPolicy`
         * and `localPolicy`. A group stays on when any of its old toggles was on; the local policy
         * routes keep their own values. The other old toggles are no longer configuration.
         */
        private fun semanticSwitches(old: JsonObject): JsonObject {
            val config = old["config"] as? JsonObject
            val upgraded = if (config == null) {
                old
            } else {
                val mocks = config["mocks"] as? JsonObject ?: JsonObject(emptyMap())
                fun toggle(name: String) = (mocks[name] as? JsonPrimitive)?.booleanOrNull ?: true
                val localPolicy = LOCAL_POLICY_ROUTES.associateWith { JsonPrimitive(toggle(it)) }
                val semantic = mapOf(
                    "blockTelemetry" to JsonPrimitive(TELEMETRY_ROUTES.any(::toggle)),
                    "useLocalPolicy" to JsonPrimitive(LOCAL_POLICY_ROUTES.any(::toggle)),
                    "localPolicy" to JsonObject(localPolicy),
                )
                old + ("config" to JsonObject(config - "mocks" + semantic))
            }
            return JsonObject(upgraded + ("version" to JsonPrimitive(10)))
        }
    }
}

/** An install of [packageName] at [versionCode] that tekit started at [claimedAt] (epoch ms). */
@Serializable
data class InstallClaim(val packageName: String, val versionCode: Long, val claimedAt: Long) {
    companion object {
        /** Longer than teksystemd's install timeout: an install older than this has ended. */
        const val WINDOW_MS = 10 * 60_000L
    }
}

/**
 * Owns `files/app-state.json`. Every read-modify-write in the process happens under one lock, so a
 * settings save cannot drop a managed-app update (or the reverse), whichever component holds which
 * instance.
 *
 * An older format is upgraded after its original is copied to `files/backup/app-state.json.v<N>`.
 * A file that cannot be decoded at all is moved to `files/backup/app-state.json.corrupt-<time>`
 * and the App starts from an empty state; Android never installs an older App over a newer one, so
 * a newer format cannot occur.
 */
class AppStateStore(context: Context) {
    private val directory = context.createDeviceProtectedStorageContext().filesDir
    private val file = directory.resolve(FILE)

    fun read(): AppState? = synchronized(LOCK) { readLocked() }

    /** Reads the current state, applies [transform] and persists the result atomically. */
    fun update(transform: (AppState) -> AppState): AppState = synchronized(LOCK) {
        val updated = transform(readLocked() ?: AppState()).copy(version = AppState.VERSION)
        write(updated)
        updated
    }

    private fun readLocked(): AppState? {
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (failure: IOException) {
            throw IllegalStateException("could not read $file", failure)
        }
        val stored = try {
            AppState.FORMAT.decode(text)
        } catch (failure: RpcException) {
            Log.e(TAG, "$FILE is unreadable; keeping a copy and starting empty", failure)
            moveToBackup("$FILE.corrupt-${System.currentTimeMillis()}")
            return null
        }
        return when (stored) {
            is StoredRecord.Current -> stored.value
            is StoredRecord.Upgraded -> {
                backup("$FILE.v${stored.from}", stored.original)
                write(stored.value)
                Log.i(TAG, "upgraded $FILE from version ${stored.from}")
                stored.value
            }
            is StoredRecord.Newer -> throw IllegalStateException(
                "$FILE has version ${stored.version}, newer than ${AppState.VERSION}",
            )
        }
    }

    private fun backup(name: String, text: String) {
        val target = backupDirectory().resolve(name)
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(text.toByteArray())
            atomic.finishWrite(stream)
        } catch (failure: IOException) {
            atomic.failWrite(stream)
            throw failure
        }
    }

    private fun moveToBackup(name: String) {
        val target = backupDirectory().resolve(name)
        if (!file.renameTo(target)) throw IllegalStateException("could not move $file to $target")
    }

    private fun backupDirectory(): File = directory.resolve(BACKUP_DIRECTORY).also { backup ->
        if (!backup.isDirectory && !backup.mkdirs()) throw IllegalStateException("could not create $backup")
    }

    private fun write(state: AppState) {
        val text = AppState.FORMAT.encode(state)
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
        private const val TAG = "AppStateStore"
        private const val FILE = "app-state.json"
        private const val BACKUP_DIRECTORY = "backup"
        private val LOCK = Any()
    }
}
