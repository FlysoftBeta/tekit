package app.tekit.protocol

import kotlinx.serialization.SerializationException

/**
 * The frames tekit-daemon sends for its AI-key subscription.
 *
 * A hold is measured on the input device, which only the daemon can open: the node belongs to
 * `system` and the App runs as a per-app uid. What a hold length means stays in the App, so no
 * threshold is duplicated in two processes. The armed frame acknowledges that the device is open,
 * because `startKeyEvents` is oneway and an unacknowledged subscription is indistinguishable from a
 * user who never pressed the key.
 */
object InputKeyFrames {
    /** Encodes the acknowledgement that the input device is open. */
    fun armed(): String = encode(InputKeyEvent(armed = true, heldMs = null))

    /** Encodes one measured hold. */
    fun hold(heldMs: Long): String = encode(InputKeyEvent(armed = false, heldMs = heldMs))

    /** @throws RpcException PROTOCOL when [text] is not a key event frame. */
    fun decode(text: String): InputKeyEvent {
        val frame = FrameCodec.decode(text)
        val response = frame as? Frame.Response
            ?: throw RpcException(ErrorCode.PROTOCOL, "a key event must arrive as a response frame")
        val event = try {
            WireJson.json.decodeFromJsonElement(InputKeyEvent.serializer(), response.result)
        } catch (failure: SerializationException) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "malformed key event: ${failure.describe()}",
                failure,
            )
        }
        if (!event.armed && event.heldMs == null) {
            throw RpcException(ErrorCode.PROTOCOL, "a key event carries neither armed nor a hold")
        }
        return event
    }

    private fun encode(event: InputKeyEvent): String =
        FrameCodec.encode(Frame.Response(0, encodeJson(InputKeyEvent.serializer(), event)))
}
