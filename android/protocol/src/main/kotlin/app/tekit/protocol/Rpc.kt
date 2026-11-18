package app.tekit.protocol

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement

private fun <T> decodeJson(serializer: KSerializer<T>, element: JsonElement, code: ErrorCode, what: String): T =
    try {
        WireJson.json.decodeFromJsonElement(serializer, element)
    } catch (e: SerializationException) {
        throw RpcException(code, "$what: ${e.message}", e)
    } catch (e: IllegalArgumentException) {
        throw RpcException(code, "$what: ${e.message}", e)
    }

fun <T> encodeJson(serializer: KSerializer<T>, value: T): JsonElement =
    WireJson.json.encodeToJsonElement(serializer, value)

/** Decodes a method's params; malformed params are the caller's fault. */
fun <P, R> Method<P, R>.decodeParams(element: JsonElement): P =
    decodeJson(params, element, ErrorCode.BAD_REQUEST, "invalid params for $name")

/** Decodes a method's result; a malformed result is a protocol violation by the callee. */
fun <P, R> Method<P, R>.decodeResult(element: JsonElement): R =
    decodeJson(result, element, ErrorCode.PROTOCOL, "invalid result for $name")

fun <P> EventType<P>.decodePayload(element: JsonElement): P =
    decodeJson(payload, element, ErrorCode.PROTOCOL, "invalid payload for $name")

/**
 * Method dispatch table. The single place where handler failures become [RpcError]: an
 * [RpcException] keeps its code, anything else becomes [ErrorCode.INTERNAL].
 */
class Handlers {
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
        return try {
            Frame.Response(id, handler(params))
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            Frame.Failure(id, e.toError())
        } catch (e: Throwable) {
            Frame.Failure(id, RpcError(ErrorCode.INTERNAL, "$method: $e"))
        }
    }
}

/**
 * One established link (after [Handshake]). Both sides may issue requests and emit events.
 *
 * The peer owns [transport] from construction on: every way the link ends goes through one
 * shutdown that closes the transport, fails in-flight calls with [ErrorCode.DISCONNECTED] and
 * completes [closed] with the reason. [onEvent] runs on the read loop; keep it short.
 */
class RpcPeer(
    val name: String,
    private val transport: FrameTransport,
    private val handlers: Handlers,
    private val onEvent: (Frame.Event) -> Unit,
    parentScope: CoroutineScope,
) {
    private val scope =
        CoroutineScope(
            parentScope.coroutineContext +
                SupervisorJob(parentScope.coroutineContext[Job]) +
                Dispatchers.IO
        )
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<Frame>>()
    private val outgoing = Channel<Frame>(Channel.UNLIMITED)
    private val closedSignal = CompletableDeferred<RpcError>()

    /** Completes once, with the reason the link ended. */
    val closed: Deferred<RpcError>
        get() = closedSignal

    val isOpen: Boolean
        get() = !closedSignal.isCompleted

    fun start() {
        scope.launch { writeLoop() }
        scope.launch { readLoop() }
    }

    suspend fun <P, R> call(method: Method<P, R>, params: P, timeout: Duration = DEFAULT_TIMEOUT): R =
        method.decodeResult(callRaw(method.name, encodeJson(method.params, params), timeout))

    suspend fun callRaw(method: String, params: JsonElement, timeout: Duration = DEFAULT_TIMEOUT): JsonElement {
        val id = nextId.getAndIncrement()
        val reply = CompletableDeferred<Frame>()
        pending[id] = reply
        try {
            if (closedSignal.isCompleted) throw RpcException(ErrorCode.DISCONNECTED, "$name: link closed")
            enqueue(Frame.Request(id, method, params))
            val frame =
                withTimeoutOrNull(timeout) { reply.await() }
                    ?: throw RpcException(ErrorCode.TIMEOUT, "$name: $method timed out after $timeout")
            return when (frame) {
                is Frame.Response -> frame.result
                is Frame.Failure -> throw RpcException.of(frame.error)
                else -> throw RpcException(ErrorCode.PROTOCOL, "$name: unexpected reply $frame")
            }
        } finally {
            pending.remove(id)
        }
    }

    fun <P> emit(type: EventType<P>, payload: P) {
        enqueue(Frame.Event(type.name, encodeJson(type.payload, payload)))
    }

    fun close(reason: RpcError = RpcError(ErrorCode.DISCONNECTED, "$name: closed locally")) {
        shutdown(reason)
    }

    private fun enqueue(frame: Frame) {
        if (outgoing.trySend(frame).isFailure) {
            throw RpcException(ErrorCode.DISCONNECTED, "$name: link closed")
        }
    }

    private suspend fun writeLoop() {
        try {
            for (frame in outgoing) {
                transport.write(frame)
            }
        } catch (e: IOException) {
            shutdown(RpcError(ErrorCode.DISCONNECTED, "$name: write failed: ${e.message}"))
        } catch (e: RpcException) {
            shutdown(e.toError())
        }
    }

    private suspend fun readLoop() {
        val reason =
            try {
                while (true) {
                    val frame = transport.read() ?: break
                    handle(frame)
                }
                RpcError(ErrorCode.DISCONNECTED, "$name: end of stream")
            } catch (e: RpcException) {
                e.toError()
            } catch (e: IOException) {
                RpcError(ErrorCode.DISCONNECTED, "$name: read failed: ${e.message}")
            }
        shutdown(reason)
    }

    private fun handle(frame: Frame) {
        when (frame) {
            is Frame.Request ->
                scope.launch {
                    val reply = handlers.dispatch(frame.id, frame.method, frame.params)
                    outgoing.trySend(reply)
                }
            // A reply for an id no longer pending belongs to a call that already timed out.
            is Frame.Response -> pending[frame.id]?.complete(frame)
            is Frame.Failure -> pending[frame.id]?.complete(frame)
            is Frame.Event -> onEvent(frame)
            is Frame.Hello,
            is Frame.HelloAck ->
                throw RpcException(ErrorCode.PROTOCOL, "$name: handshake frame after handshake")
        }
    }

    private fun shutdown(reason: RpcError) {
        if (!closedSignal.complete(reason)) return
        outgoing.close()
        closeQuietly(transport)
        for ((id, reply) in pending) {
            reply.complete(Frame.Failure(id, RpcError(ErrorCode.DISCONNECTED, reason.message)))
        }
        scope.cancel()
    }

    companion object {
        val DEFAULT_TIMEOUT: Duration = 10.seconds
    }
}

/**
 * Link setup. The initiating side (the superior, or the side that connects) sends
 * [Frame.Hello]; the accepting side answers [Frame.HelloAck] or a [Frame.Failure] with id 0.
 * On any failure the caller still owns and must close the transport.
 */
object Handshake {
    val TIMEOUT: Duration = 5.seconds

    suspend fun initiate(transport: FrameTransport, hello: Frame.Hello, expected: Role): Frame.HelloAck =
        withDeadline(transport, "handshake with $expected") { read ->
            transport.write(hello)
            when (val frame = read()) {
                is Frame.HelloAck ->
                    if (frame.role == expected) {
                        frame
                    } else {
                        throw RpcException(ErrorCode.PROTOCOL, "expected $expected, got ${frame.role}")
                    }
                is Frame.Failure -> throw RpcException.of(frame.error)
                else -> throw RpcException(ErrorCode.PROTOCOL, "expected hello_ack, got $frame")
            }
        }

    /** [validate] returns null to accept the peer or the error to reject it with. */
    suspend fun accept(
        transport: FrameTransport,
        ack: Frame.HelloAck,
        expected: Role,
        validate: (Frame.Hello) -> RpcError?,
    ): Frame.Hello =
        withDeadline(transport, "handshake from $expected") { read ->
            val hello =
                read() as? Frame.Hello ?: throw RpcException(ErrorCode.PROTOCOL, "expected hello")
            val rejection =
                when {
                    hello.protocolVersion != Endpoints.PROTOCOL_VERSION ->
                        RpcError(ErrorCode.PROTOCOL, "protocol ${hello.protocolVersion} unsupported")
                    hello.role != expected ->
                        RpcError(ErrorCode.PROTOCOL, "expected $expected, got ${hello.role}")
                    else -> validate(hello)
                }
            if (rejection != null) {
                transport.write(Frame.Failure(0, rejection))
                throw RpcException.of(rejection)
            }
            transport.write(ack)
            hello
        }

    private suspend fun <T> withDeadline(
        transport: FrameTransport,
        what: String,
        block: (read: () -> Frame) -> T,
    ): T = coroutineScope {
        val expired = AtomicBoolean(false)
        val watchdog = launch {
            delay(TIMEOUT)
            expired.set(true)
            closeQuietly(transport)
        }
        fun lost(cause: Throwable?): RpcException =
            if (expired.get()) {
                RpcException(ErrorCode.TIMEOUT, "$what timed out", cause)
            } else {
                RpcException(ErrorCode.DISCONNECTED, "$what: link lost", cause)
            }
        try {
            withContext(Dispatchers.IO) { block { transport.read() ?: throw lost(null) } }
        } catch (e: IOException) {
            throw lost(e)
        } finally {
            watchdog.cancel()
        }
    }
}

/** Closing is the release point; a failure to close leaves nothing further to release. */
fun closeQuietly(resource: java.io.Closeable) {
    try {
        resource.close()
    } catch (_: IOException) {}
}
