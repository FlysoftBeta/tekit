package app.tekit.state

import android.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

/**
 * Decodes the opaque installer `appConfig` extra.
 *
 * The installer only transports the Base64 payload; the App is the only validator. Both the Base64
 * text and the JSON are decoded strictly, so a payload this build does not understand is rejected
 * as a whole instead of being partially applied.
 */
object InstallerAppConfig {
    /**
     * Decodes [encoded] with the platform Base64 decoder and the standard (not URL-safe) alphabet.
     */
    fun decode(encoded: String): AppConfig =
        decode(encoded) { value -> Base64.decode(value, Base64.NO_WRAP) }

    /**
     * Decodes [encoded] using [decodeBase64].
     *
     * The decoder is injectable so the JVM tests exercise the same path without the Android
     * framework.
     *
     * @throws IllegalArgumentException when the payload is not Base64 or not a strict [AppConfig].
     */
    internal fun decode(encoded: String, decodeBase64: (String) -> ByteArray): AppConfig {
        val raw =
            try {
                decodeBase64(encoded).toString(Charsets.UTF_8)
            } catch (failure: IllegalArgumentException) {
                throw IllegalArgumentException("installer appConfig is not valid Base64", failure)
            }
        return decodeJson(raw)
    }

    /**
     * Strictly decodes [raw] as [AppConfig]: malformed JSON and unknown fields are errors, while an
     * absent field keeps its default. The log fields of a version 1 state record are accepted and
     * ignored, so an installer config written for that shape still applies.
     *
     * @throws IllegalArgumentException when [raw] is not a valid [AppConfig] document.
     */
    internal fun decodeJson(raw: String): AppConfig =
        try {
            val document = AppStateCodec.json.parseToJsonElement(raw)
            AppStateCodec.json.decodeFromJsonElement(
                AppConfig.serializer(),
                if (document is JsonObject) AppStateCodec.withoutLogDurations(document) else document,
            )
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
