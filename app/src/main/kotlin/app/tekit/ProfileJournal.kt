package app.tekit

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

private const val PROFILE_JOURNAL_VERSION = 1

/**
 * One step of the main-user App's handoff into a managed Primary.
 *
 * The journal is a recovery hint, not product state. Its phase is read once at process start to
 * resolve the runtime role and is guarded by [ProfileJournalStore] so a missing or damaged record
 * falls back to [ProfileJournalPhase.NONE] instead of crashing the App.
 */
@Serializable
enum class ProfileJournalPhase {
    NONE,
    PREPARED,
    ACTIVATION_REQUESTED,
    HANDED_OFF,
}

/**
 * Recovery record for the profile migration.
 *
 * [profileUserId] is the managed profile user, [managedVersionCode] and [managedVersionName] are
 * the App build installed there, and [updatedAt] lets recovery tell a live handoff from an old
 * record. The record lives in its own file, separate from the AppState schema.
 */
@Serializable
data class ProfileJournal(
    val version: Int = PROFILE_JOURNAL_VERSION,
    val phase: ProfileJournalPhase,
    val profileUserId: Int? = null,
    val managedVersionCode: Int? = null,
    val managedVersionName: String? = null,
    val parentUserId: Int? = null,
    val updatedAt: Long = 0L,
) {
    companion object {
        const val CURRENT_VERSION: Int = PROFILE_JOURNAL_VERSION

        /** The missing-file value: no migration has been prepared. */
        fun none(): ProfileJournal = ProfileJournal(phase = ProfileJournalPhase.NONE)
    }
}

/**
 * Strict versioned JSON for the profile journal.
 *
 * The version must be present and current; an unknown version, malformed JSON, unknown field or
 * missing phase is rejected so the loader can fall back to [ProfileJournal.none].
 */
internal object ProfileJournalCodec {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    fun encode(journal: ProfileJournal): String {
        require(journal.version == ProfileJournal.CURRENT_VERSION) {
            "refusing to encode profile journal version ${journal.version}; current is " +
                ProfileJournal.CURRENT_VERSION
        }
        return json.encodeToString(ProfileJournal.serializer(), journal)
    }

    fun decode(text: String): ProfileJournal {
        val element =
            try {
                json.parseToJsonElement(text)
            } catch (failure: SerializationException) {
                throw IllegalArgumentException("malformed profile journal JSON: ${failure.message}", failure)
            }
        val record =
            element as? JsonObject
                ?: throw IllegalArgumentException("profile journal must be a JSON object")
        val versionElement = record["version"] as? JsonPrimitive
        if (versionElement == null || versionElement.isString) {
            throw IllegalArgumentException("profile journal has no numeric version")
        }
        val version =
            versionElement.intOrNull
                ?: throw IllegalArgumentException(
                    "profile journal version must be an integer but is '${versionElement.content}'",
                )
        if (version != ProfileJournal.CURRENT_VERSION) {
            throw IllegalArgumentException(
                "profile journal version $version is not supported; current is " +
                    ProfileJournal.CURRENT_VERSION,
            )
        }
        return try {
            json.decodeFromJsonElement(ProfileJournal.serializer(), record)
        } catch (failure: SerializationException) {
            throw IllegalArgumentException("invalid profile journal: ${failure.message}", failure)
        }
    }
}
