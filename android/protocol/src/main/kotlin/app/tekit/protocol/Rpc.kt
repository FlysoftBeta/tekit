package app.tekit.protocol

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement

private fun <T> decodeJson(serializer: KSerializer<T>, element: JsonElement, code: ErrorCode, what: String): T =
    try {
        WireJson.json.decodeFromJsonElement(serializer, element)
    } catch (e: SerializationException) {
        throw RpcException(code, "$what: ${e.describe()}", e)
    } catch (e: IllegalArgumentException) {
        throw RpcException(code, "$what: ${e.describe()}", e)
    }

fun <T> encodeJson(serializer: KSerializer<T>, value: T): JsonElement =
    WireJson.json.encodeToJsonElement(serializer, value)

/** Decodes a method's params; malformed params are the caller's fault. */
fun <P, R> Method<P, R>.decodeParams(element: JsonElement): P =
    decodeJson(params, element, ErrorCode.BAD_REQUEST, "invalid params for $name")

/** Decodes a method's result; a malformed result is a protocol violation by the callee. */
fun <P, R> Method<P, R>.decodeResult(element: JsonElement): R =
    decodeJson(result, element, ErrorCode.PROTOCOL, "invalid result for $name")

/**
 * Method dispatch table. The single place where handler failures become [RpcError]: an
 * [RpcException] keeps its code, anything else becomes [ErrorCode.INTERNAL]. The wire only carries a
 * message, so [onUnexpected] receives the original of every non-[RpcException] failure to log its
 * stack where the handler ran.
 */
class Handlers(private val onUnexpected: (method: String, failure: Throwable) -> Unit) {
    private val table = ConcurrentHashMap<String, suspend (JsonElement) -> JsonElement>()

    fun <P, R> on(method: Method<P, R>, handler: suspend (P) -> R) {
        onRaw(method.name) { raw -> encodeJson(method.result, handler(method.decodeParams(raw))) }
    }

    fun onRaw(name: String, handler: suspend (JsonElement) -> JsonElement) {
        val previous = table.putIfAbsent(name, handler)
        require(previous == null) { "handler for $name registered twice" }
    }

    /** Returns a [Frame.Response] or [Frame.Failure] for request [id]. */
    suspend fun dispatch(id: Long, method: String, params: JsonElement): Frame {
        val handler =
            table[method]
                ?: return Frame.Failure(id, RpcError(ErrorCode.UNKNOWN_METHOD, "no method $method"))
        return guard(id, method) { handler(params) }
    }

    /** Runs [block] and converts its outcome into the reply frame for [method]; the one place that does so. */
    suspend fun guard(id: Long, method: String, block: suspend () -> JsonElement): Frame {
        return try {
            Frame.Response(id, block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            Frame.Failure(id, e.toError())
        } catch (e: Throwable) {
            // Includes LinkageError: a hidden API missing on this ROM fails one method, not the process.
            onUnexpected(method, e)
            Frame.Failure(id, RpcError(ErrorCode.INTERNAL, "$method: ${e.describe()}"))
        }
    }
}
