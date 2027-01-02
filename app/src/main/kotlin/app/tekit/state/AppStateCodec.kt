package app.tekit.state

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Versioned codec for `app-state.json`.
 *
 * Records are strictly decoded: malformed JSON, unknown fields, a missing envelope version and a
 * newer version are all errors, never silently patched. The single compatibility path is
 * [upgrades], which moves an older record one version at a time; a version without an upgrade step
 * is rejected instead of guessed.
 */
object AppStateCodec {
    const val CURRENT_VERSION: Int = 6

    val json: Json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    /**
     * The upgrade chain, keyed by source version: `n` maps to a function producing a `n + 1`
     * record. Version 2 measures log windows in lines and bounds the log by size. Version 3 adds
     * the MDM disguise assignments; their first-run selection is done by the App. Version 4 adds
     * the dehydrated suspension flag. Version 5 stores the App configuration without VPN intent.
     * Version 6 starts the system-app blocklist with its default empty list.
     */
    val upgrades: Map<Int, (JsonObject) -> JsonObject> = mapOf(
        1 to { record ->
            val config = record["config"]
            val upgraded = if (config is JsonObject) record + ("config" to withoutLogDurations(config)) else record
            JsonObject(upgraded + ("version" to JsonPrimitive(2)))
        },
        2 to { record -> JsonObject(record + ("version" to JsonPrimitive(3))) },
        3 to { record ->
            JsonObject(record + ("notHydrated" to JsonPrimitive(false)) + ("version" to JsonPrimitive(4)))
        },
        4 to { record -> JsonObject(record - "vpnWanted" + ("version" to JsonPrimitive(5))) },
        5 to { record -> JsonObject(record - "appListBlocklist" + ("version" to JsonPrimitive(6))) },
    )

    /** Drops the `logCollect` fields of a version 1 config that have no counterpart. */
    internal fun withoutLogDurations(config: JsonObject): JsonObject {
        val logCollect = config["logCollect"] as? JsonObject ?: return config
        return JsonObject(config + ("logCollect" to JsonObject(logCollect - LOG_DURATION_FIELDS)))
    }

    private val LOG_DURATION_FIELDS = setOf("postTriggerSeconds", "retentionDays")

    /**
     * Decodes one record, upgrading older versions to [CURRENT_VERSION].
     *
     * @throws IllegalArgumentException for malformed JSON, unknown fields, a missing version, a
     *   version that [upgrades] cannot reach, or a version newer than [CURRENT_VERSION].
     */
    fun decode(text: String): AppState {
        val record = decodeRecord(text)
        val version = versionOf(record)
        val upgraded = upgrade(record, version)
        return try {
            json.decodeFromJsonElement(AppState.serializer(), upgraded)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("invalid app state: ${e.message}", e)
        }
    }

    /** Encodes the current version; [AppState.version] must be [CURRENT_VERSION]. */
    fun encode(state: AppState): String {
        require(state.version == CURRENT_VERSION) {
            "refusing to encode app state version ${state.version}; current is $CURRENT_VERSION"
        }
        return json.encodeToString(AppState.serializer(), state)
    }

    /**
     * Reads only the envelope version. The store uses it to name the backup of a record that is
     * about to be upgraded.
     *
     * @throws IllegalArgumentException when the record is not a JSON object or has no integer
     *   version.
     */
    fun versionOf(text: String): Int = versionOf(decodeRecord(text))

    private fun versionOf(record: JsonObject): Int {
        val element = record["version"] ?: throw IllegalArgumentException("app state has no version")
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) {
            throw IllegalArgumentException("app state version must be a number")
        }
        return primitive.intOrNull
            ?: throw IllegalArgumentException(
                "app state version must be an integer but is '${primitive.content}'",
            )
    }

    private fun upgrade(record: JsonObject, version: Int): JsonObject {
        if (version > CURRENT_VERSION) {
            throw IllegalArgumentException(
                "app state version $version is newer than the supported $CURRENT_VERSION",
            )
        }
        var current = record
        var from = version
        while (from < CURRENT_VERSION) {
            val step =
                upgrades[from]
                    ?: throw IllegalArgumentException("app state has no upgrade from version $from")
            current = step(current)
            from += 1
            val produced = versionOf(current)
            if (produced != from) {
                throw IllegalArgumentException(
                    "app state upgrade from version ${from - 1} produced version $produced",
                )
            }
        }
        return current
    }

    private fun decodeRecord(text: String): JsonObject {
        val element =
            try {
                json.parseToJsonElement(text)
            } catch (e: SerializationException) {
                throw IllegalArgumentException("malformed app state JSON: ${e.message}", e)
            }
        return element as? JsonObject
            ?: throw IllegalArgumentException("app state must be a JSON object")
    }
}
