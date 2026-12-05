package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * The reply of one bridge call (`ISystemdService.call`): the method's result or its error. Part of
 * the frozen upgrade contract, so its JSON shape never changes.
 */
@Serializable
sealed interface Frame {
    @Serializable
    @SerialName("response")
    data class Response(val id: Long, val result: JsonElement) : Frame

    @Serializable
    @SerialName("failure")
    data class Failure(val id: Long, val error: RpcError) : Frame
}

object WireJson {
    val json: Json = Json {
        classDiscriminator = "type"
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = false
        isLenient = false
    }
}

/** Strict JSON encoding of [Frame]. */
object FrameCodec {
    fun encode(frame: Frame): String = WireJson.json.encodeToString(Frame.serializer(), frame)

    fun decode(text: String): Frame =
        try {
            WireJson.json.decodeFromString(Frame.serializer(), text)
        } catch (e: SerializationException) {
            throw RpcException(ErrorCode.PROTOCOL, "malformed frame: ${e.describe()}", e)
        } catch (e: IllegalArgumentException) {
            throw RpcException(ErrorCode.PROTOCOL, "malformed frame: ${e.describe()}", e)
        }
}
