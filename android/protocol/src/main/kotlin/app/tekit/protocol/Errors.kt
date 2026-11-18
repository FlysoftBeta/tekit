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
    @SerialName("unsupported_mode") UNSUPPORTED_MODE(false),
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

@Serializable data class RpcError(val code: ErrorCode, val message: String)

class RpcException(val code: ErrorCode, message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    fun toError(): RpcError = RpcError(code, message ?: code.name)

    companion object {
        fun of(error: RpcError): RpcException = RpcException(error.code, error.message)
    }
}
