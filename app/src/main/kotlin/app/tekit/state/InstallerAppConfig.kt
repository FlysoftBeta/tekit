package app.tekit.state

import java.nio.charset.CharacterCodingException
import java.util.Base64
import kotlinx.serialization.SerializationException

/**
 * Decodes the opaque installer `appConfig` extra.
 *
 * The installer only transports the Base64 payload; the App is the only validator. Both the Base64
 * text and the JSON are decoded strictly, so a payload this build does not understand is rejected
 * as a whole instead of being partially applied.
 */
object InstallerAppConfig {
    /** Reads the unwrapped standard Base64 payload that Bootstrap supplies to Primary. */
    fun decode(encoded: String): AppConfig {
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException("installer appConfig is not valid Base64", failure)
        }
        val raw = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (failure: CharacterCodingException) {
            throw IllegalArgumentException("installer appConfig is not valid UTF-8", failure)
        }
        return decodeJson(raw)
    }

    /**
     * Strictly decodes [raw] as [AppConfig]: malformed JSON and unknown fields are errors, while an
     * absent field keeps its default.
     *
     * @throws IllegalArgumentException when [raw] is not a valid [AppConfig] document.
     */
    private fun decodeJson(raw: String): AppConfig =
        try {
            AppStateCodec.json.decodeFromString(AppConfig.serializer(), raw)
        } catch (failure: SerializationException) {
            throw IllegalArgumentException(
                "invalid installer appConfig JSON: ${failure.message}",
                failure,
            )
        }

    /**
     * Whether the installer config may be applied to the state of this process.
     *
     * A record that already existed belongs to the user and is never overwritten; within one
     * process the extra is applied at most once.
     */
    fun shouldApply(stateExistedAtStart: Boolean, alreadyApplied: Boolean): Boolean =
        !stateExistedAtStart && !alreadyApplied
}
