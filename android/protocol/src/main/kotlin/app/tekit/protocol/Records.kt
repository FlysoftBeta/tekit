package app.tekit.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * How one persisted record was found on disk. Every persisted record is a JSON object with a
 * top-level integer `version`; the rules for changing a format are in `docs/upgrade.md`.
 */
sealed interface StoredRecord<out T> {
    /** Written in the current format. */
    data class Current<T>(val value: T) : StoredRecord<T>

    /**
     * Written by an older release and upgraded in memory. The caller backs up [original] and
     * writes [value] back before using it.
     */
    data class Upgraded<T>(val value: T, val from: Int, val original: String) : StoredRecord<T>

    /** Written by a newer release (a self-update rollback); it cannot be decoded here. */
    data class Newer(val version: Int) : StoredRecord<Nothing>
}

/**
 * One record format: its current version, the strict serializer for that version and one upgrade
 * step per older version. `upgrades[n]` turns a version-n object into a version-(n+1) object and
 * must set `version` itself. Formats only move forward; there are no downgrade steps.
 */
class RecordFormat<T>(
    val name: String,
    val current: Int,
    private val serializer: KSerializer<T>,
    private val upgrades: Map<Int, (JsonObject) -> JsonObject> = emptyMap(),
) {
    init {
        require(current >= 1) { "$name: versions start at 1" }
        require(upgrades.keys.all { it in 1 until current }) { "$name: upgrade steps must be below $current" }
    }

    /** Decodes [text]; a malformed record is [ErrorCode.BAD_REQUEST]. */
    fun decode(text: String): StoredRecord<T> {
        val root = try {
            WireJson.json.parseToJsonElement(text) as? JsonObject
        } catch (failure: IllegalArgumentException) {
            throw corrupt("not JSON: ${failure.describe()}", failure)
        } ?: throw corrupt("not a JSON object")
        val version = (root["version"] as? JsonPrimitive)?.takeIf { it.isString.not() }?.intOrNull
            ?: throw corrupt("no integer version")
        return when {
            version == current -> StoredRecord.Current(strict(root))
            version > current -> StoredRecord.Newer(version)
            version < 1 -> throw corrupt("version $version is invalid")
            else -> StoredRecord.Upgraded(strict(upgrade(root, version)), version, text)
        }
    }

    fun encode(value: T): String = WireJson.json.encodeToString(serializer, value) + "\n"

    private fun upgrade(root: JsonObject, from: Int): JsonObject {
        var record = root
        for (version in from until current) {
            val step = upgrades[version] ?: throw corrupt("no upgrade from version $version")
            record = step(record)
        }
        return record
    }

    private fun strict(root: JsonObject): T = try {
        WireJson.json.decodeFromJsonElement(serializer, root)
    } catch (failure: IllegalArgumentException) {
        throw corrupt("does not match version $current: ${failure.describe()}", failure)
    }

    private fun corrupt(detail: String, cause: Throwable? = null): RpcException =
        RpcException(ErrorCode.BAD_REQUEST, "$name $detail", cause)
}
