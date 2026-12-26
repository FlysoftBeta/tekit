package app.tekit.protocol

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement

/** One method of the table: its wire name and the strict serializers of its params and result. */
class Method<P, R>(
    val name: String,
    val params: KSerializer<P>,
    val result: KSerializer<R>,
)

private fun <T> decodeJson(
    serializer: KSerializer<T>,
    element: JsonElement,
    code: ErrorCode,
    what: String,
): T =
    try {
        WireJson.json.decodeFromJsonElement(serializer, element)
    } catch (e: SerializationException) {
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
 * Method dispatch table. This is the only place where handler failures become [RpcError]: an
 * [RpcException] keeps its code and is reported to [onRpcFailure]. [onUnexpected] receives other
 * handler failures, which become [ErrorCode.INTERNAL]. The callbacks receive the original exception
 * in the process running the handler. Cancellation is propagated.
 */
class Handlers(
    private val onUnexpected: (method: String, failure: Throwable) -> Unit,
    private val onRpcFailure: (method: String, failure: RpcException) -> Unit = { _, _ -> },
) {
    private val table = ConcurrentHashMap<String, suspend (JsonElement) -> JsonElement>()

    fun <P, R> on(method: Method<P, R>, handler: suspend (P) -> R) {
        onRaw(method.name) { params ->
            val decoded = method.decodeParams(params)
            encodeJson(method.result, handler(decoded))
        }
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

    /** Runs [block] and converts its outcome into the reply frame for [method]. */
    suspend fun guard(id: Long, method: String, block: suspend () -> JsonElement): Frame =
        try {
            Frame.Response(id, block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            onRpcFailure(method, e)
            Frame.Failure(id, e.toError())
        } catch (e: Throwable) {
            onUnexpected(method, e)
            Frame.Failure(id, RpcError(ErrorCode.INTERNAL, "$method: ${e.describe()}"))
        }
}
