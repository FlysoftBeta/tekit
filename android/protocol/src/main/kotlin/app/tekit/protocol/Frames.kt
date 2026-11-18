package app.tekit.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

@Serializable
sealed interface Frame {
    @Serializable
    @SerialName("hello")
    data class Hello(
        val role: Role,
        val protocolVersion: Int,
        val pid: Int,
        val uid: Int,
        val token: String?,
    ) : Frame

    @Serializable
    @SerialName("hello_ack")
    data class HelloAck(val role: Role, val pid: Int, val uid: Int) : Frame

    @Serializable
    @SerialName("request")
    data class Request(val id: Long, val method: String, val params: JsonElement) : Frame

    @Serializable
    @SerialName("response")
    data class Response(val id: Long, val result: JsonElement) : Frame

    @Serializable
    @SerialName("failure")
    data class Failure(val id: Long, val error: RpcError) : Frame

    @Serializable
    @SerialName("event")
    data class Event(val name: String, val payload: JsonElement) : Frame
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

/** Length-prefixed JSON framing: 4-byte big-endian length, then UTF-8 JSON. */
object FrameCodec {
    const val MAX_FRAME_BYTES = 1 shl 20

    fun encode(frame: Frame): String = WireJson.json.encodeToString(Frame.serializer(), frame)

    fun decode(text: String): Frame =
        try {
            WireJson.json.decodeFromString(Frame.serializer(), text)
        } catch (e: SerializationException) {
            throw RpcException(ErrorCode.PROTOCOL, "malformed frame: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw RpcException(ErrorCode.PROTOCOL, "malformed frame: ${e.message}", e)
        }

    fun write(output: DataOutputStream, frame: Frame) {
        val bytes = encode(frame).toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FRAME_BYTES) {
            throw RpcException(ErrorCode.BAD_REQUEST, "frame of ${bytes.size} bytes exceeds limit")
        }
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    /** Returns null on a clean end of stream before a frame starts. */
    fun read(input: DataInputStream): Frame? {
        val firstByte = input.read()
        if (firstByte == -1) return null
        val length = (firstByte shl 24) or (input.readUnsignedShort() shl 8) or input.readUnsignedByte()
        if (length < 0 || length > MAX_FRAME_BYTES) {
            throw RpcException(ErrorCode.PROTOCOL, "invalid frame length $length")
        }
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return decode(String(bytes, Charsets.UTF_8))
    }
}
