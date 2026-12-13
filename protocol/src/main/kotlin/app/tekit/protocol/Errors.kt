package app.tekit.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The single error vocabulary of every process. [mayHaveExecuted] states whether the failed request
 * could still have taken effect; consumers use it instead of retrying blindly.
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

/** The peer was not ready or stopped answering; the same request may succeed later. */
val ErrorCode.transient: Boolean
    get() = this == ErrorCode.UNAVAILABLE || this == ErrorCode.DISCONNECTED || this == ErrorCode.TIMEOUT

@Serializable
data class RpcError(val code: ErrorCode, val message: String)

class RpcException(val code: ErrorCode, message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    fun toError(): RpcError = RpcError(code, message ?: code.name)
}

/**
 * A readable account of a failure: the class and message of every exception in the cause chain that
 * says something new. An [RpcException] message is already written for its reader, so its class name
 * is left out.
 */
fun Throwable.describe(): String {
    val parts = mutableListOf<String>()
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < MAX_DESCRIBED) {
        val message = current.message?.takeIf { it.isNotBlank() }
        val part = when {
            current is RpcException -> message ?: current.code.name
            message == null -> current.javaClass.simpleName
            else -> "${current.javaClass.simpleName}: $message"
        }
        if (parts.lastOrNull() != part) parts += part
        current = current.cause
        depth++
    }
    return parts.joinToString(" <- ")
}

private const val MAX_DESCRIBED = 4
