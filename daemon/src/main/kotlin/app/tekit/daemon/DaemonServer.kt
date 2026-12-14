package app.tekit.daemon

import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.CompanionTunTake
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
 * to the primary, while the companion TUN channel allows an offer from the companion, a take from
 * the primary and a withdrawal from either, and connection-owner lookups belong to the primary
 * while a main-user companion session is attached. Typed methods bypass [handlers] and the
 * exclusive gate.
 *
 * Generic mutating methods take the lifecycle exclusively before their handler runs and are
 * refused with UNAVAILABLE while another exclusive operation holds it or the instance is stopping;
 * read-only methods are dispatched directly. The params JSON is parsed strictly and dispatched
 * through [handlers]; file methods use the separate [fileHandlers] table. Received generic-call
 * descriptors are closed on this side after the handler and before the reply.
 *
 * The App can hold this binder before the first session is published, while this instance still
 * takes over from another one. Such a generic call waits for [firstSession] instead of being
 * refused.
 *
 * Two descriptors outlive their call: a log stream sink belongs to [LogStreams] until that stream
 * ends, and an accepted companion TUN belongs to [CompanionTun] under its token until another token
 * replaces it, it is withdrawn or the daemon exits. This class closes each of them only when the
 * request is rejected.
 */
internal class DaemonServer(
    private val scope: CoroutineScope,
    val handlers: Handlers,
    val fileHandlers: FileHandlers,
    private val tasks: SystemTasks,
    private val logs: LogStreams,
    private val companionTun: CompanionTun<ParcelFileDescriptor>,
    private val companionOwners: CompanionOwnerLookup,
    private val keys: InputKeys,
    private val session: () -> AppSession?,
    private val companionSession: () -> AppSession?,
    private val firstSession: Job,
    private val exclusive: (String) -> AutoCloseable,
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
        if (!isPrimaryCaller(Binder.getCallingUid())) {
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
     * Holds the companion's TUN under [token]. An offer with the held token keeps the held
     * descriptor and closes the offered one; another token replaces the held descriptor. The store
     * owns the received descriptor after acceptance; this server closes it only when the request
     * is refused.
     */
    override fun offerCompanionTun(
        token: String?,
        tun: ParcelFileDescriptor?,
        callback: IDaemonCallback?,
    ) {
        if (callback == null) {
            tun?.let(::closeFd)
            Log.w(TAG, "dropping a companion TUN offer without a callback")
            return
        }
        if (!SessionAccess.allowsCompanionTunOffer(callerRole(Binder.getCallingUid()))) {
            tun?.let(::closeFd)
            replyFailure(
                callback,
                ErrorCode.PERMISSION_DENIED,
                "only the companion session may offer the primary user's TUN",
            )
            return
        }
        if (tun == null) {
            replyFailure(callback, ErrorCode.BAD_REQUEST, "a TUN descriptor is required")
            return
        }
        if (token.isNullOrBlank()) {
            closeFd(tun)
            replyFailure(callback, ErrorCode.BAD_REQUEST, "a companion TUN token is required")
            return
        }
        companionTun.offer(tun, token)
        reply(callback, Frame.Response(0, JsonNull))
    }

    /**
     * Writes a new duplicate of the held TUN into `tun[0]`; the App closes it. The call is
     * synchronous because the descriptor travels in this transaction, not in a reply frame. The
     * reply frame result carries the held token as [CompanionTunTake]. The held descriptor and
     * token stay in [companionTun] for later takes.
     */
    override fun takeCompanionTun(tun: Array<ParcelFileDescriptor?>?): String {
        if (!SessionAccess.allowsCompanionTunTake(callerRole(Binder.getCallingUid()))) {
            return encodeFailure(
                ErrorCode.PERMISSION_DENIED,
                "only the attached App may take the companion TUN",
            )
        }
        if (tun == null || tun.size != 1) {
            return encodeFailure(
                ErrorCode.BAD_REQUEST,
                "the companion TUN array must hold one descriptor",
            )
        }
        var duplicate: ParcelFileDescriptor? = null
        return try {
            val taken = companionTun.take()
                ?: return encodeFailure(ErrorCode.NOT_FOUND, "no companion TUN is available")
            duplicate = taken.tun
            val result = encodeJson(CompanionTunTake.serializer(), CompanionTunTake(taken.token))
            tun[0] = taken.tun
            duplicate = null
            FrameCodec.encode(Frame.Response(0, result))
        } catch (failure: Throwable) {
            duplicate?.let(::closeFd)
            Log.e(TAG, "could not duplicate the companion TUN: ${failure.describe()}", failure)
            encodeFailure(
                ErrorCode.INTERNAL,
                "could not duplicate the companion TUN: ${failure.describe()}",
            )
        }
    }

    /** Withdraws the held TUN for either attached role, closing the daemon's descriptor. */
    override fun withdrawCompanionTun(callback: IDaemonCallback?) {
        if (callback == null) {
            Log.w(TAG, "dropping a companion TUN withdrawal without a callback")
            return
        }
        if (!SessionAccess.allowsCompanionTunWithdraw(callerRole(Binder.getCallingUid()))) {
            replyFailure(
                callback,
                ErrorCode.PERMISSION_DENIED,
                "only an attached App session may withdraw the companion TUN",
            )
            return
        }
        companionTun.withdraw()
        reply(callback, Frame.Response(0, JsonNull))
    }

    /**
     * Resolves one connection owner through the main-user companion App. Only the primary session
     * may ask, and only while a companion session is attached; every other caller, an invalid
     * address or port, an unavailable companion and a failed provider query answer null. The lookup
     * is synchronous and runs outside the generic dispatcher and exclusive gate.
     */
    override fun resolveCompanionOwner(
        protocol: Int,
        sourceIp: String?,
        sourcePort: Int,
        targetIp: String?,
        targetPort: Int,
    ): String? {
        val role = callerRole(Binder.getCallingUid())
        if (!SessionAccess.allowsCompanionOwnerLookup(role, companionSession() != null)) {
            return null
        }
        val query = companionOwnerQuery(protocol, sourceIp, sourcePort, targetIp, targetPort)
            ?: return null
        return companionOwners.lookup(query)
    }

    /**
     * Reports completed AI-key holds through [callback] until the daemon stops. The key's input node
     * belongs to `system`, so this process is the only one that can open it.
     */
    override fun startKeyEvents(callback: IDaemonCallback?) {
        if (callback == null) {
            Log.w(TAG, "dropping a key subscription without a callback")
            return
        }
        if (session()?.appUid != Binder.getCallingUid()) {
            reply(
                callback,
                Frame.Failure(
                    0,
                    RpcError(ErrorCode.PERMISSION_DENIED, "only the attached App may call tekit-daemon"),
                ),
            )
            return
        }
        keys.subscribe(callback)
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
        if (!isPrimaryCaller(Binder.getCallingUid())) {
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

    private fun callerRole(callerUid: Int): CallerRole? =
        SessionAccess.role(callerUid, session()?.appUid, companionSession()?.appUid)

    private fun isPrimaryCaller(callerUid: Int): Boolean =
        callerRole(callerUid) == CallerRole.PRIMARY

    private fun encodeFailure(code: ErrorCode, message: String): String =
        FrameCodec.encode(Frame.Failure(0, RpcError(code, message)))

    private fun replyFailure(callback: IDaemonCallback, code: ErrorCode, message: String) {
        reply(callback, Frame.Failure(0, RpcError(code, message)))
    }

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
                dispatch(callerUid, method, paramsJson, files, requiresFile)
            } finally {
                files.forEach(::closeFd)
            }
            reply(callback, frame)
        }
    }

    private suspend fun dispatch(
        callerUid: Int,
        method: String?,
        paramsJson: String?,
        files: List<ParcelFileDescriptor>,
        requiresFile: Boolean,
    ): Frame {
        withTimeoutOrNull(FIRST_SESSION_TIMEOUT_MS) { firstSession.join() }
        val primary = session()
        val companion = companionSession()
        val role = SessionAccess.role(callerUid, primary?.appUid, companion?.appUid)
        val app = when (role) {
            CallerRole.PRIMARY -> primary
            CallerRole.COMPANION -> companion
            null -> null
        }
        if (role == null || app == null) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.PERMISSION_DENIED, "only the attached App may call tekit-daemon"),
            )
        }
        val name = method?.takeIf { it.isNotBlank() }
            ?: return Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "the method name is required"))
        if (!SessionAccess.allows(role, name)) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.PERMISSION_DENIED, "the companion session may not call $name"),
            )
        }
        if (role == CallerRole.COMPANION && requiresFile) {
            return Frame.Failure(
                0,
                RpcError(ErrorCode.PERMISSION_DENIED, "the companion session may not use file calls"),
            )
        }
        if (requiresFile && files.isEmpty()) {
            return Frame.Failure(0, RpcError(ErrorCode.BAD_REQUEST, "a file descriptor is required"))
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
            dispatchHandler(name, paramsJson, files, requiresFile)
        } finally {
            gate?.close()
        }
    }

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
        } catch (failure: IOException) {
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
