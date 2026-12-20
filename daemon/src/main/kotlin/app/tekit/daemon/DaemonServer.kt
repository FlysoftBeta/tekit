package app.tekit.daemon

import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.Method
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.decodeParams
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * The daemon binder the App receives through the bridge.
 *
 * Generic calls are authenticated against the attached sessions: the caller must run as the primary
 * session's [AppSession.appUid] or the main-user companion's, or the reply is PERMISSION_DENIED.
 * The primary session keeps every generic method; the companion session may call only the methods
 * in [CompanionMethods]. A caller UID that matches neither session, or both, is refused. Each
 * typed binder method checks the role it requires directly: task snapshots and log streams belong
 * to the primary. Typed methods bypass [handlers] and the exclusive gate.
 *
 * Generic mutating methods take the lifecycle exclusively and revalidate the caller's attachment
 * before dispatch. A failed gate acquisition returns UNAVAILABLE. Read-only methods are
 * dispatched directly. The dispatcher parses params JSON strictly and uses the [handlers] and
 * [fileHandlers] tables. This server closes received generic-call descriptors before sending the reply.
 *
 * The App can hold this binder before the first session is published, while this instance still
 * takes over from another one. Such a generic call waits for the first Primary session.
 *
 * A log stream sink belongs to [LogStreams] until the stream ends. This class closes the sink
 * when the request is rejected.
 */
internal class DaemonServer(
    private val scope: CoroutineScope,
    val handlers: Handlers,
    val fileHandlers: FileHandlers,
    private val tasks: SystemTasks,
    private val logs: LogStreams,
    session: () -> DaemonCaller?,
    companionSession: () -> DaemonCaller?,
    firstSession: Job,
    exclusive: (String) -> AutoCloseable,
) : IDaemonService.Stub() {
    private val dispatcher = DaemonCallDispatcher(
        handlers, fileHandlers, session, companionSession, firstSession, exclusive,
    )

    override fun call(method: String?, paramsJson: String?, callback: IDaemonCallback?) {
        submit(
            callerUid = Binder.getCallingUid(),
            method = method,
            paramsJson = paramsJson,
            files = emptyList(),
            requiresFile = false,
            callback = callback,
        )
    }

    override fun callWithFile(
        method: String?,
        paramsJson: String?,
        file: ParcelFileDescriptor?,
        callback: IDaemonCallback?,
    ) {
        submit(
            callerUid = Binder.getCallingUid(),
            method = method,
            paramsJson = paramsJson,
            files = if (file == null) emptyList() else listOf(file),
            requiresFile = true,
            callback = callback,
        )
    }

    override fun callWithFiles(
        method: String?,
        paramsJson: String?,
        files: Array<ParcelFileDescriptor>?,
        callback: IDaemonCallback?,
    ) {
        val present = files?.filterNotNull().orEmpty()
        if (files == null || present.size != files.size) {
            present.forEach(::closeFd)
            submit(
                callerUid = Binder.getCallingUid(),
                method = method,
                paramsJson = paramsJson,
                files = emptyList(),
                requiresFile = true,
                callback = callback,
            )
            return
        }
        submit(
            callerUid = Binder.getCallingUid(),
            method = method,
            paramsJson = paramsJson,
            files = present,
            requiresFile = true,
            callback = callback,
        )
    }

    /**
     * Opens the system's snapshot of a task into `snapshot[0]`; the App closes it. The call is
     * synchronous because the descriptor travels in this transaction, not in a reply frame.
     */
    override fun openTaskSnapshot(taskId: Int, snapshot: Array<ParcelFileDescriptor?>?): String {
        if (!dispatcher.isPrimaryCaller(Binder.getCallingUid())) {
            return encodeFailure(ErrorCode.PERMISSION_DENIED, "only the attached App may call tekit-daemon")
        }
        if (snapshot == null || snapshot.size != 1) {
            return encodeFailure(ErrorCode.BAD_REQUEST, "the snapshot array must hold one descriptor")
        }
        val frame = try {
            snapshot[0] = tasks.openSnapshot(taskId)
            Frame.Response(0, JsonNull)
        } catch (failure: RpcException) {
            Frame.Failure(0, failure.toError())
        } catch (failure: Throwable) {
            Log.e(TAG, "could not open the snapshot of task $taskId: ${failure.describe()}", failure)
            Frame.Failure(
                0,
                RpcError(
                    ErrorCode.INTERNAL,
                    "could not open the snapshot of task $taskId: ${failure.describe()}",
                ),
            )
        }
        return FrameCodec.encode(frame)
    }

    /**
     * Streams logcat into [sink] until the App closes its read end. The method returns at once; the
     * stream reports its end through [callback] and owns [sink] from then on.
     */
    override fun startLogStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) {
        startStream(sink, callback, logs::startLogcat)
    }

    /** Copies one dmesg snapshot into [sink] and closes it; the stream owns [sink]. */
    override fun startDmesgStream(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) {
        startStream(sink, callback, logs::startDmesg)
    }

    /** Copies the whole logcat buffer into [sink] and closes it; the stream owns [sink]. */
    override fun startLogcatDump(sink: ParcelFileDescriptor?, callback: IDaemonCallback?) {
        startStream(sink, callback, logs::startLogcatDump)
    }

    /**
     * Validates a stream request once for both commands. The server closes the descriptor only on a
     * rejection; after [start] returns, the stream is its single owner.
     */
    private fun startStream(
        sink: ParcelFileDescriptor?,
        callback: IDaemonCallback?,
        start: (ParcelFileDescriptor, IDaemonCallback) -> Unit,
    ) {
        if (callback == null) {
            sink?.let(::closeFd)
            Log.w(TAG, "dropping a log stream without a callback")
            return
        }
        if (!dispatcher.isPrimaryCaller(Binder.getCallingUid())) {
            sink?.let(::closeFd)
            reply(
                callback,
                Frame.Failure(
                    0,
                    RpcError(ErrorCode.PERMISSION_DENIED, "only the attached App may call tekit-daemon"),
                ),
            )
            return
        }
        if (sink == null) {
            reply(
                callback,
                Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "a log sink descriptor is required")),
            )
            return
        }
        start(sink, callback)
    }

    private fun encodeFailure(code: ErrorCode, message: String): String =
        FrameCodec.encode(Frame.Failure(0, RpcError(code, message)))

    /** Registers more plain methods after construction; later daemon components use this. */
    fun register(block: Handlers.() -> Unit) {
        handlers.block()
    }

    /** Registers a descriptor method; the handler owns the descriptors only for the call. */
    fun <P, R> registerFile(
        method: Method<P, R>,
        handler: suspend (P, List<ParcelFileDescriptor>) -> R,
    ) {
        fileHandlers.register(method, handler)
    }

    private fun submit(
        callerUid: Int,
        method: String?,
        paramsJson: String?,
        files: List<ParcelFileDescriptor>,
        requiresFile: Boolean,
        callback: IDaemonCallback?,
    ) {
        if (callback == null) {
            Log.w(TAG, "dropping a call to ${method ?: "an unnamed method"} without a callback")
            files.forEach(::closeFd)
            return
        }
        scope.launch {
            val frame = try {
                dispatcher.dispatch(callerUid, method, paramsJson, files, requiresFile)
            } finally {
                files.forEach(::closeFd)
            }
            reply(callback, frame)
        }
    }

    private fun reply(callback: IDaemonCallback, frame: Frame) {
        try {
            callback.onFrame(FrameCodec.encode(frame))
        } catch (failure: RemoteException) {
            Log.w(TAG, "could not deliver the reply: ${failure.describe()}")
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not deliver the reply: ${failure.describe()}", failure)
        }
    }

    private fun closeFd(fd: ParcelFileDescriptor) {
        try {
            fd.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close a call descriptor: ${failure.describe()}", failure)
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-service"
    }
}

/** Authorizes Binder callers and dispatches generic calls under the appropriate lifecycle gate. */
internal class DaemonCallDispatcher(
    private val handlers: Handlers,
    private val fileHandlers: FileHandlers,
    private val session: () -> DaemonCaller?,
    private val companionSession: () -> DaemonCaller?,
    private val firstSession: Job,
    private val exclusive: (String) -> AutoCloseable,
) {
    private fun attachedCaller(callerUid: Int): SessionAccess.Caller? =
        SessionAccess.caller(callerUid, session(), companionSession())

    fun isPrimaryCaller(callerUid: Int): Boolean = attachedCaller(callerUid)?.role == CallerRole.PRIMARY

    suspend fun dispatch(
        callerUid: Int,
        method: String?,
        paramsJson: String?,
        files: List<ParcelFileDescriptor>,
        requiresFile: Boolean,
    ): Frame {
        withTimeoutOrNull(FIRST_SESSION_TIMEOUT_MS) { firstSession.join() }
        val caller = attachedCaller(callerUid) ?: return deniedCaller()
        val name = method?.takeIf { it.isNotBlank() }
            ?: return Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "the method name is required"))
        if (!SessionAccess.allows(caller.role, name)) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.PERMISSION_DENIED, "the attached session may not call $name"),
            )
        }
        if (caller.role == CallerRole.COMPANION && requiresFile) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.PERMISSION_DENIED, "the companion session may not use file calls"),
            )
        }
        if (requiresFile && files.isEmpty()) {
            return Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "a file descriptor is required"))
        }
        if (!MutatingMethods.requiresExclusive(name)) {
            return dispatchHandler(name, paramsJson, files, requiresFile)
        }
        val gate = try {
            exclusive(name)
        } catch (failure: RpcException) {
            return Frame.Failure(0, failure.toError())
        }
        return gate.use {
            val current = attachedCaller(callerUid)
            if (current == null || current.role != caller.role || current.attachment !== caller.attachment) {
                return@use deniedCaller()
            }
            dispatchHandler(name, paramsJson, files, requiresFile)
        }
    }

    private fun deniedCaller(): Frame.Failure = Frame.Failure(
        0,
        RpcError(ErrorCode.PERMISSION_DENIED, "only the attached App may call tekit-daemon"),
    )

    private suspend fun dispatchHandler(
        name: String,
        paramsJson: String?,
        files: List<ParcelFileDescriptor>,
        requiresFile: Boolean,
    ): Frame {
        if (requiresFile) {
            val handler = fileHandlers.handler(name)
                ?: return Frame.Failure(0, RpcError(ErrorCode.UNKNOWN_METHOD, "no file method $name"))
            val params = try {
                parseParams(paramsJson)
            } catch (failure: RpcException) {
                return Frame.Failure(0, failure.toError())
            }
            return handlers.guard(0, name) { handler(params, files) }
        }
        val params = try {
            parseParams(paramsJson)
        } catch (failure: RpcException) {
            return Frame.Failure(0, failure.toError())
        }
        return handlers.dispatch(0, name, params)
    }

    private fun parseParams(paramsJson: String?): JsonElement {
        if (paramsJson == null) {
            throw RpcException(ErrorCode.BAD_REQUEST, "params JSON is required")
        }
        return try {
            WireJson.json.parseToJsonElement(paramsJson)
        } catch (failure: SerializationException) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "invalid params JSON: ${failure.describe()}",
                failure,
            )
        } catch (failure: IllegalArgumentException) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "invalid params JSON: ${failure.describe()}",
                failure,
            )
        }
    }

    private companion object {
        /** Below the App's 30 s call deadline, so the App gets an answer instead of a timeout. */
        const val FIRST_SESSION_TIMEOUT_MS = 20_000L
    }
}

/**
 * The descriptor methods (`mdm.install`, `update.install`, `log.snapshot`, ...) added by later
 * components. Every entry decodes its method's params strictly and returns the encoded result, so
 * the dispatcher can treat plain and file methods the same way.
 */
internal class FileHandlers {
    private val table =
        ConcurrentHashMap<String, suspend (JsonElement, List<ParcelFileDescriptor>) -> JsonElement>()

    fun <P, R> register(
        method: Method<P, R>,
        handler: suspend (P, List<ParcelFileDescriptor>) -> R,
    ) {
        registerRaw(method.name) { params, files ->
            encodeJson(method.result, handler(method.decodeParams(params), files))
        }
    }

    fun registerRaw(
        name: String,
        handler: suspend (JsonElement, List<ParcelFileDescriptor>) -> JsonElement,
    ) {
        require(name.isNotBlank()) { "the file method name is blank" }
        val previous = table.putIfAbsent(name, handler)
        require(previous == null) { "a file handler for $name is already registered" }
    }

    fun handler(
        method: String,
    ): (suspend (JsonElement, List<ParcelFileDescriptor>) -> JsonElement)? = table[method]
}
