package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The only error vocabulary across all processes. [mayHaveExecuted] tells the consumer whether the
 * requested side effect could have happened anyway.
 */
@Serializable
enum class ErrorCode(val mayHaveExecuted: Boolean) {
    @SerialName("unavailable") UNAVAILABLE(false),
    @SerialName("bad_request") BAD_REQUEST(false),
    @SerialName("unknown_method") UNKNOWN_METHOD(false),
    @SerialName("not_found") NOT_FOUND(false),
    @SerialName("permission_denied") PERMISSION_DENIED(false),
    @SerialName("protocol") PROTOCOL(false),
    @SerialName("timeout") TIMEOUT(true),
    @SerialName("disconnected") DISCONNECTED(true),
    @SerialName("io_error") IO_ERROR(true),
    @SerialName("internal") INTERNAL(true),
}

/**
 * The peer was not ready, was busy, or stopped answering: the same request may succeed when retried
 * later. Retrying is still only safe where the request is idempotent, since two of these codes say
 * it may have executed.
 */
val ErrorCode.transient: Boolean
    get() = this == ErrorCode.UNAVAILABLE || this == ErrorCode.DISCONNECTED || this == ErrorCode.TIMEOUT

@Serializable data class RpcError(val code: ErrorCode, val message: String)

class RpcException(val code: ErrorCode, message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    fun toError(): RpcError = RpcError(code, message ?: code.name)

    companion object {
        fun of(error: RpcError): RpcException = RpcException(error.code, error.message)
    }
}

/**
 * Human-readable account of a failure that keeps what the original carried: the class and message of
 * the exception and of each cause that says something new. An [RpcException]'s message was already
 * written for the reader, so it starts the chain without its class name.
 */
fun Throwable.describe(): String {
    val parts = mutableListOf<String>()
    var current: Throwable? = this
    val seen = mutableSetOf<Throwable>()
    while (current != null && seen.add(current) && parts.size < MAX_DESCRIBED_CAUSES) {
        val message = current.message?.takeIf { it.isNotBlank() }
        val part = when {
            current is RpcException -> message ?: current.code.name
            message == null -> current.javaClass.simpleName
            else -> "${current.javaClass.simpleName}: $message"
        }
        // A wrapper whose message is its cause's toString() adds nothing.
        if (parts.none { it.contains(part) }) parts += part
        current = current.cause
    }
    return parts.joinToString(" ← ")
}

private const val MAX_DESCRIBED_CAUSES = 4
