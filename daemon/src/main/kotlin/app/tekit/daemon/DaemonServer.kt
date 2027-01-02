package app.tekit.daemon

import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.AppRole
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Handlers
import app.tekit.protocol.HydrationState
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.protocol.decodeParams
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/**
 * The daemon binder the App receives through the bridge.
 *
 * Every call is authenticated against the attached session: the caller must run as
 * [AppSession.appUid] or the reply is PERMISSION_DENIED. Mutating methods take the lifecycle
 * exclusively before their handler runs and are refused with UNAVAILABLE while another exclusive
 * operation holds it or the instance is stopping; read-only methods are dispatched directly. The
 * params JSON is parsed strictly and dispatched through [handlers]; file methods use the separate
 * [fileHandlers] table, so install and update implementations are added later without changing this
 * class. The received descriptors are always closed on this side, after the handler and before the
 * reply.
 *
 * The App can hold this binder before the first session is published, while this instance still takes
 * over from another one. Such a call waits for [firstSession] instead of being refused.
 *
 * A log stream descriptor is the exception: once validated it belongs to [LogStreams] until that
 * stream ends, so this class closes it only when the request is rejected.
 */
internal class DaemonServer(
    private val scope: CoroutineScope,
    val handlers: Handlers,
    val fileHandlers: FileHandlers,
    private val tasks: SystemTasks,
    private val logs: LogStreams,
    private val session: () -> AppSession?,
    private val companionSession: () -> AppSession?,
    private val firstSession: Job,
    private val exclusive: (String) -> Lifecycle.Exclusive,
    private val hydration: () -> HydrationState,
) : IDaemonService.Stub() {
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
        val accepted = if (files != null && present.size == files.size) {
            present
        } else {
            present.forEach(::closeFd)
            emptyList()
        }
        submit(
            callerUid = Binder.getCallingUid(),
            method = method,
            paramsJson = paramsJson,
            files = accepted,
            requiresFile = true,
            callback = callback,
        )
    }

    /**
     * Opens the system's snapshot of a task into `snapshot[0]`; the App closes it. The call is
     * synchronous because the descriptor travels in this transaction, not in a reply frame.
     */
    override fun openTaskSnapshot(taskId: Int, snapshot: Array<ParcelFileDescriptor?>?): String {
        aidlAccessFailure("task snapshots")?.let { return FrameCodec.encode(it) }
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

    override fun openFloatingDisplay(paramsJson: String?, surface: Surface?, owner: IBinder?, callback: IDaemonCallback?) {
        val job = liveFloatCall(Methods.DockDisplayOpen, callback) {
            if (surface == null || owner == null) {
                throw RpcException(ErrorCode.BAD_REQUEST, "A floating display surface and owner are required")
            }
            val params = Methods.DockDisplayOpen.decodeParams(parseParams(paramsJson))
            tasks.dockSplit.openLiveFloat(params, surface, owner)
        }
        if (job == null) surface?.release() else job.invokeOnCompletion { surface?.release() }
    }

    override fun closeLiveFloat(owner: IBinder?, callback: IDaemonCallback?) {
        liveFloatCall(Methods.DockLiveClose, callback) {
            if (owner != null) tasks.dockSplit.finishLiveFloat(owner)
        }
    }

    override fun dismissFloatingDisplay(owner: IBinder?, callback: IDaemonCallback?) =
        returnFloatingDisplayToBackground(owner, callback)

    override fun returnFloatingDisplayToBackground(owner: IBinder?, callback: IDaemonCallback?) {
        liveFloatCall(Methods.DockDisplayDismiss, callback) {
            if (owner != null) tasks.dockSplit.finishLiveFloat(owner, foreground = false)
        }
    }

    override fun configureFloatingDisplay(
        owner: IBinder?, surface: Surface?, width: Int, height: Int, densityDpi: Int, callback: IDaemonCallback?,
    ) {
        val job = liveFloatCall(Methods.DockDisplayConfigure, callback) {
            if (owner != null) tasks.dockSplit.configureLiveFloat(owner, surface, width, height, densityDpi)
        }
        if (job == null) surface?.release() else job.invokeOnCompletion { surface?.release() }
    }

    override fun forwardLiveFloatTouch(owner: IBinder?, event: MotionEvent?) {
        if (event == null) return
        try {
            if (owner == null || aidlAccessFailure("floating input") != null) return
            val identity = Binder.clearCallingIdentity()
            try {
                tasks.dockSplit.forwardLiveTouch(owner, event)
            } catch (failure: Exception) {
                Log.w(TAG, "Could not forward floating display input", failure)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        } finally {
            event.recycle()
        }
    }

    override fun updateFloatingTapRegion(owner: IBinder?, windowSession: IBinder?, window: IBinder?,
                                         left: Int, top: Int, width: Int, height: Int) {
        if (owner == null || windowSession == null || window == null || aidlAccessFailure("floating focus") != null) return
        val identity = Binder.clearCallingIdentity()
        try {
            tasks.dockSplit.updateFloatingTapRegion(owner, windowSession, window, left, top, width, height)
        } catch (failure: Exception) {
            Log.w(TAG, "Could not update the floating task's touch region", failure)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun <R> liveFloatCall(method: Method<*, R>, callback: IDaemonCallback?, operation: () -> R): Job? {
        if (callback == null) return null
        aidlAccessFailure(method.name)?.let {
            reply(callback, it)
            return null
        }
        return scope.launch {
            val result = handlers.guard(0, method.name) {
                exclusive(method.name).use {
                    encodeJson(method.result, operation())
                }
            }
            reply(callback, result)
        }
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
     * Validates a stream request. The server closes the descriptor on rejection. When [start]
     * accepts the request, the stream owns the descriptor.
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
        val failure = aidlAccessFailure("log streams", surface = "logs")
        if (failure != null) {
            sink?.let(::closeFd)
            reply(callback, failure)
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

    private fun aidlAccessFailure(operation: String, surface: String = operation): Frame.Failure? {
        val app = session()
        if (app?.appUid != Binder.getCallingUid()) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.PERMISSION_DENIED, "only the attached App may call tekit-daemon"),
            )
        }
        if (app.role != AppRole.MAIN) {
            return Frame.Failure(0, RpcError(ErrorCode.PERMISSION_DENIED, "$operation require the Main role"))
        }
        val state = hydration()
        if (!HydrationGate.allowsAidl(state)) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.UNAVAILABLE, "tekit-daemon is $state and does not serve $surface"),
            )
        }
        return null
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
        val submittedSession = callerSession(callerUid)
        val awaitFirstSession = submittedSession == null && !firstSession.isCompleted
        val started = if (files.isEmpty()) null else AtomicBoolean()
        val job = scope.launch {
            started?.set(true)
            val frame = try {
                val caller = if (awaitFirstSession) {
                    withTimeoutOrNull(FIRST_SESSION_TIMEOUT_MS) { firstSession.join() }
                    callerSession(callerUid)
                } else {
                    submittedSession
                }
                dispatch(caller, method, paramsJson, files, requiresFile)
            } finally {
                files.forEach(::closeFd)
            }
            reply(callback, frame)
        }
        if (started != null) {
            job.invokeOnCompletion {
                // A cancelled launch can complete without entering the handler's finally block.
                if (!started.get()) files.forEach(::closeFd)
            }
        }
    }

    private fun callerSession(uid: Int): AppSession? =
        session()?.takeIf { it.appUid == uid } ?: companionSession()?.takeIf { it.appUid == uid }

    private suspend fun dispatch(
        caller: AppSession?,
        method: String?,
        paramsJson: String?,
        files: List<ParcelFileDescriptor>,
        requiresFile: Boolean,
    ): Frame {
        if (caller == null) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.PERMISSION_DENIED, "only the attached App may call tekit-daemon"),
            )
        }
        val name = method?.takeIf { it.isNotBlank() }
            ?: return Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "the method name is required"))
        if (!RoleAccess.allows(caller.role, name)) {
            return Frame.Failure(
                0,
                RpcError(
                    ErrorCode.PERMISSION_DENIED,
                    "$name is not available to the ${caller.role.name.lowercase()} App role",
                ),
            )
        }
        if (requiresFile && files.isEmpty()) {
            return Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "a file descriptor is required"))
        }
        val before = hydration()
        if (!HydrationGate.allows(name, before)) {
            return unavailable(name, before)
        }
        // A write is refused before its handler runs while another exclusive operation holds the
        // instance, the instance is starting or stopping, or the wait times out. Read-only methods
        // bypass the gate so status and hello stay answerable during a long operation.
        val gate = if (MutatingMethods.requiresExclusive(name)) {
            try {
                exclusive(name)
            } catch (failure: RpcException) {
                return Frame.Failure(0, failure.toError())
            }
        } else {
            null
        }
        return try {
            val after = hydration()
            if (!HydrationGate.allows(name, after)) return unavailable(name, after)
            if (gate != null) {
                val current = if (caller.role == AppRole.MAIN) session() else companionSession()
                if (current !== caller) {
                    return Frame.Failure(0, RpcError(ErrorCode.DISCONNECTED, "the attached App session changed"))
                }
            }
            withContext(DaemonCall(caller, gate)) {
                dispatchHandler(name, paramsJson, files, requiresFile)
            }
        } finally {
            gate?.close()
        }
    }

    private fun unavailable(method: String, state: HydrationState): Frame =
        Frame.Failure(
            0,
            RpcError(
                ErrorCode.UNAVAILABLE,
                "$method is not available while tekit-daemon is $state",
            ),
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
        } catch (failure: Exception) {
            Log.w(TAG, "could not close a call descriptor: ${failure.describe()}", failure)
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-service"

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
