package app.tekit.state

import java.nio.charset.CharacterCodingException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Versioned codec for `app-state.json`.
 *
 * The current schema requires explicit JSON booleans for `config.autoActivation` and `vpnWanted`.
 * [upgrades] moves an older record one version at a time.
 */
object AppStateCodec {
    const val CURRENT_VERSION: Int = 3

    val json: Json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    /**
     * The upgrade chain, keyed by source version: `n` maps to a function producing a `n + 1`
     * record. The supported schema range starts at version 3.
     */
    val upgrades: Map<Int, (JsonObject) -> JsonObject> = emptyMap()

    internal data class DecodedRecord(val sourceVersion: Int, val state: AppState)

    /**
     * Decodes one record, upgrading older versions to [CURRENT_VERSION].
     *
     * @throws IllegalArgumentException for invalid records and unsupported versions.
     */
    fun decode(text: String): AppState = decodeVersionedRecord(text).state

    internal fun decodeVersionedRecord(bytes: ByteArray): DecodedRecord =
        decodeVersionedRecord(decodeUtf8(bytes))

    private fun decodeVersionedRecord(text: String): DecodedRecord {
        val record = parseRecord(text)
        val sourceVersion = versionOf(record)
        return DecodedRecord(sourceVersion, decodeCurrentState(upgrade(record, sourceVersion)))
    }

    internal fun decodeCurrentRecord(bytes: ByteArray): AppState {
        val record = parseRecord(decodeUtf8(bytes))
        val version = versionOf(record)
        require(version == CURRENT_VERSION) { "app state version $version must be $CURRENT_VERSION" }
        return decodeCurrentState(record)
    }

    private fun decodeUtf8(bytes: ByteArray): String =
        try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("app state is not valid UTF-8", e)
        }

    private fun requireExplicitBoolean(value: JsonElement?, field: String) {
        require(value is JsonPrimitive && !value.isString && (value.content == "true" || value.content == "false")) {
            "app state $field must be a JSON boolean"
        }
    }

    private fun decodeCurrentState(record: JsonObject): AppState {
        val config = record["config"] as? JsonObject
        requireExplicitBoolean(config?.get("autoActivation"), "config.autoActivation")
        requireExplicitBoolean(record["vpnWanted"], "vpnWanted")
        record["installerConfigPending"]?.let { requireExplicitBoolean(it, "installerConfigPending") }
        return try {
            json.decodeFromJsonElement(AppState.serializer(), record)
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

    private fun parseRecord(text: String): JsonObject {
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
