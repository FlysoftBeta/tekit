package app.tekit

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.CompanionTunTake
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.InstalledPackage
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.ProfileEnsureParams
import app.tekit.protocol.ProfileEnsureResult
import app.tekit.protocol.ProfileInstallSelfParams
import app.tekit.protocol.ProfileStatus
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.RpcException
import app.tekit.protocol.TaskParams
import app.tekit.protocol.WireJson
import app.tekit.protocol.decodeResult
import app.tekit.protocol.describe
import app.tekit.protocol.encodeJson
import app.tekit.vpn.CompanionTunLease
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

/**
 * The App's only RPC path to tekit-daemon.
 *
 * Generic calls use one oneway AIDL call plus a one-shot callback: [call] serves the plain method
 * table and [callWithFile] and [callWithFiles] serve the descriptor methods. Every failure is
 * converted once, here, into an [RpcException]: a dead binder is DISCONNECTED (possibly executed),
 * no reply within the caller's deadline is TIMEOUT (possibly executed), and a `failure` frame keeps
 * the daemon's error code. The deadline is [TIMEOUT_MS] unless the caller covers a longer method
 * timeout. The typed binder methods [openTaskSnapshot], [takeCompanionTun] and
 * [resolveCompanionOwner] are synchronous calls on dedicated threads with their own deadlines.
 *
 * A descriptor handed to [callWithFile] belongs to this client from the moment of the call: the
 * binder transaction duplicates it for the daemon, so this side closes it after the call whatever
 * the outcome. The descriptor handed to [offerCompanionTun] remains with the caller and is not
 * closed here; [takeCompanionTun] returns a new duplicate with the token of its TUN, and the
 * caller closes the descriptor.
 */
class DaemonClient(
    private val daemon: () -> IDaemonService? = DaemonRegistry::daemon,
) {
    /** One thread for the synchronous snapshot call, so a wedged daemon cannot park an IO pool. */
    private val snapshotExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tekit-snapshot").apply { isDaemon = true }
    }

    @Volatile
    private var snapshotStuck = false

    /** One thread for the synchronous companion TUN call, separate from snapshot reads. */
    private val companionTunExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tekit-companion-tun").apply { isDaemon = true }
    }

    @Volatile
    private var companionTunStuck = false

    /** One thread for the synchronous connection owner lookup, separate from descriptor calls. */
    private val ownerLookupExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tekit-owner-lookup").apply { isDaemon = true }
    }

    @Volatile
    private var ownerLookupStuck = false

    suspend fun <P, R> call(method: Method<P, R>, params: P, timeoutMs: Long = TIMEOUT_MS): R =
        exchange(method, params, timeoutMs) { service, paramsJson, callback ->
            service.call(method.name, paramsJson, callback)
        }

    suspend fun <P, R> callWithFile(
        method: Method<P, R>,
        params: P,
        file: ParcelFileDescriptor,
        timeoutMs: Long = TIMEOUT_MS,
    ): R =
        try {
            exchange(method, params, timeoutMs) { service, paramsJson, callback ->
                service.callWithFile(method.name, paramsJson, file, callback)
            }
        } finally {
            close(file)
        }

    /** Like [callWithFile] for an ordered descriptor list; every descriptor is closed here. */
    suspend fun <P, R> callWithFiles(
        method: Method<P, R>,
        params: P,
        files: List<ParcelFileDescriptor>,
        timeoutMs: Long = TIMEOUT_MS,
    ): R =
        try {
            exchange(method, params, timeoutMs) { service, paramsJson, callback ->
                service.callWithFiles(method.name, paramsJson, files.toTypedArray(), callback)
            }
        } finally {
            files.forEach(::close)
        }

    /**
     * Hands [sink] to tekit-daemon, which starts `logcat` and writes every line into it until the
     * App closes the read end of the pipe.
     *
     * The binder transaction duplicates the descriptor; this side closes [sink] before returning,
     * as for [callWithFile]. The call is oneway, so it does not wait for the stream to end.
     */
    fun startLogcatStream(sink: ParcelFileDescriptor, callback: IDaemonCallback? = null) {
        startStream(sink, callback) { service, target -> service.startLogStream(sink, target) }
    }

    /** Hands [sink] to tekit-daemon for one `dmesg -r` snapshot; the stream closes it when done. */
    fun startDmesgStream(sink: ParcelFileDescriptor, callback: IDaemonCallback? = null) {
        startStream(sink, callback) { service, target -> service.startDmesgStream(sink, target) }
    }

    /** Hands [sink] to tekit-daemon for the whole logcat buffer; the stream closes it when done. */
    fun startLogcatDump(sink: ParcelFileDescriptor, callback: IDaemonCallback? = null) {
        startStream(sink, callback) { service, target -> service.startLogcatDump(sink, target) }
    }

    private fun startStream(
        sink: ParcelFileDescriptor,
        callback: IDaemonCallback?,
        send: (IDaemonService, IDaemonCallback) -> Unit,
    ) {
        try {
            val service = daemon()
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
            try {
                send(service, callback ?: NOOP_CALLBACK)
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.DISCONNECTED,
                    "tekit-daemon died before a log stream: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not start a log stream: ${failure.describe()}",
                    failure,
                )
            }
        } finally {
            close(sink)
        }
    }

    /** The system's recent tasks of user 0, most recent first. */
    suspend fun recentTasks(): RecentTasks = call(Methods.TasksRecent, Unit)

    /** Brings a recent task to the front the way the system recents screen does. */
    suspend fun taskStart(taskId: Int) = call(Methods.TasksStart, TaskParams(taskId))

    /** Removes a recent task (and finishes its activities) like swiping its card away; idempotent. */
    suspend fun taskRemove(taskId: Int) = call(Methods.TasksRemove, TaskParams(taskId))

    /** The foreground switches of user 0 from [since] on, skipping [ignoredActivities]. */
    suspend fun foregroundSwitches(since: Long, ignoredActivities: List<String>): ForegroundSwitches =
        call(Methods.UsageForeground, ForegroundSwitchesParams(since, ignoredActivities))

    /** The managed profile of the main user as the system reports it. */
    suspend fun profileStatus(): ProfileStatus = call(Methods.ProfileStatus, Unit)

    /** Creates or adopts the managed profile; the daemon's own timeout and the reply are covered. */
    suspend fun profileEnsure(params: ProfileEnsureParams): ProfileEnsureResult =
        call(Methods.ProfileEnsure, params, profileRpcTimeout(params.timeoutMs))

    /** Installs this App's base APK into the managed profile; readiness and install both wait. */
    suspend fun profileInstallSelf(params: ProfileInstallSelfParams): InstalledPackage =
        call(Methods.ProfileInstallSelf, params, profileRpcTimeout(params.timeoutMs, phases = 2))

    /**
     * Opens the system's persisted snapshot of task [taskId], or null when there is none.
     *
     * The descriptor travels in the binder transaction, so `IDaemonService.openTaskSnapshot` answers
     * with an encoded frame instead of a callback. The AIDL method has no deadline of its own, so
     * the call runs on one dedicated daemon thread and this side waits at most
     * [SNAPSHOT_TIMEOUT_MS]. A binder call cannot be interrupted, so a call that overruns marks the
     * daemon as wedged and disables snapshot reads for the rest of the process instead of stacking
     * blocked IO threads behind it; the dock then keeps its icon placeholders.
     */
    fun openTaskSnapshot(taskId: Int): ParcelFileDescriptor? {
        if (snapshotStuck) return null
        val service = daemon() ?: return null
        val call = try {
            snapshotExecutor.submit(Callable { openSnapshot(service, taskId) })
        } catch (failure: RejectedExecutionException) {
            Log.w(TAG, "could not queue the snapshot call of task $taskId: ${failure.describe()}")
            return null
        }
        return try {
            call.get(SNAPSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            snapshotStuck = true
            Log.w(
                TAG,
                "the snapshot call of task $taskId did not return within $SNAPSHOT_TIMEOUT_MS ms; " +
                    "snapshot reads are disabled for this process",
            )
            null
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (failure: ExecutionException) {
            Log.w(TAG, "the snapshot call of task $taskId failed: ${failure.cause?.describe()}")
            null
        }
    }

    /**
     * Offers [tun] as the primary user's TUN under [token] with the companion role. The oneway call
     * returns when tekit-daemon replies through the one-shot callback; a `failure` frame is thrown
     * as an [RpcException]. The caller keeps [tun], which this client does not close.
     */
    suspend fun offerCompanionTun(tun: ParcelFileDescriptor, token: String) {
        awaitSuccess("offerCompanionTun") { service, callback ->
            service.offerCompanionTun(token, tun, callback)
        }
    }

    /**
     * Withdraws the primary user's held TUN as either attached role. The daemon closes and clears
     * its descriptor before replying through the one-shot callback.
     */
    suspend fun withdrawCompanionTun() {
        awaitSuccess("withdrawCompanionTun") { service, callback ->
            service.withdrawCompanionTun(callback)
        }
    }

    /**
     * Takes a new duplicate of the primary user's held TUN with its token, or null when none is
     * held.
     *
     * The synchronous binder call runs on a dedicated thread with a deadline. The caller owns the
     * returned descriptor and closes it. A failure frame other than NOT_FOUND, a dead binder, a
     * missing daemon, a malformed token result and a timeout are thrown as [RpcException].
     */
    fun takeCompanionTun(): CompanionTunLease? {
        if (companionTunStuck) {
            throw RpcException(
                ErrorCode.TIMEOUT,
                "the previous companion TUN call is still blocked; tekit-daemon is not answering it",
            )
        }
        val service = daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
        val call = try {
            companionTunExecutor.submit(Callable { takeTun(service) })
        } catch (failure: RejectedExecutionException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "could not queue the companion TUN call: ${failure.describe()}",
                failure,
            )
        }
        return try {
            call.get(TUN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            companionTunStuck = true
            throw RpcException(
                ErrorCode.TIMEOUT,
                "tekit-daemon did not return the companion TUN within $TUN_TIMEOUT_MS ms",
            )
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RpcException(
                ErrorCode.TIMEOUT,
                "waiting for the companion TUN was interrupted",
                failure,
            )
        } catch (failure: ExecutionException) {
            val cause = failure.cause
            if (cause is RpcException) {
                throw cause
            }
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not take the companion TUN: ${cause?.describe()}",
                cause,
            )
        }
    }

    /**
     * Resolves the owner of one connection through tekit-daemon and the main-user companion.
     *
     * The synchronous binder call runs on a dedicated thread and this side waits at most
     * [OWNER_LOOKUP_TIMEOUT_MS]. A missing daemon, a dead binder, a failed call, a timeout and an
     * unknown owner all answer null. A call that overruns marks the lookup as stalled, so later
     * lookups answer null instead of queueing behind it.
     */
    fun resolveCompanionOwner(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
    ): String? {
        if (ownerLookupStuck) return null
        val service = daemon() ?: return null
        val sourceIp = source.address?.hostAddress ?: source.hostString
        val targetIp = target.address?.hostAddress ?: target.hostString
        val call = try {
            ownerLookupExecutor.submit(Callable {
                resolveOwner(service, protocol, sourceIp, source.port, targetIp, target.port)
            })
        } catch (failure: RejectedExecutionException) {
            Log.w(TAG, "could not queue the connection owner lookup: ${failure.describe()}")
            return null
        }
        return try {
            call.get(OWNER_LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            ownerLookupStuck = true
            Log.w(
                TAG,
                "the connection owner lookup did not return within $OWNER_LOOKUP_TIMEOUT_MS ms; " +
                    "owner lookups are disabled for this process",
            )
            null
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (failure: ExecutionException) {
            Log.w(TAG, "the connection owner lookup failed: ${failure.cause?.describe()}")
            null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "the connection owner lookup failed: ${failure.describe()}", failure)
            null
        }
    }

    /** The synchronous owner lookup; runs on the dedicated owner-lookup thread. */
    private fun resolveOwner(
        service: IDaemonService,
        protocol: Int,
        sourceIp: String,
        sourcePort: Int,
        targetIp: String,
        targetPort: Int,
    ): String? = try {
        service.resolveCompanionOwner(protocol, sourceIp, sourcePort, targetIp, targetPort)
            ?.takeIf { it.isNotBlank() }
    } catch (failure: RemoteException) {
        Log.w(TAG, "tekit-daemon died during the connection owner lookup: ${failure.describe()}")
        null
    } catch (failure: RuntimeException) {
        Log.w(TAG, "could not resolve the connection owner: ${failure.describe()}", failure)
        null
    }

    /** The synchronous TUN body; runs on the dedicated companion TUN thread. */
    private fun takeTun(service: IDaemonService): CompanionTunLease? {
        val tun = arrayOfNulls<ParcelFileDescriptor>(1)
        val reply = try {
            service.takeCompanionTun(tun)
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.DISCONNECTED,
                "tekit-daemon died before returning the companion TUN: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not take the companion TUN: ${failure.describe()}",
                failure,
            )
        }
        if (reply == null) {
            throw RpcException(ErrorCode.PROTOCOL, "tekit-daemon sent a null companion TUN frame")
        }
        return when (val frame = FrameCodec.decode(reply)) {
            is Frame.Response -> {
                val descriptor = tun[0]
                    ?: throw RpcException(ErrorCode.PROTOCOL, "tekit-daemon returned no companion TUN")
                val token = try {
                    WireJson.json.decodeFromJsonElement(
                        CompanionTunTake.serializer(),
                        frame.result,
                    ).token
                } catch (failure: SerializationException) {
                    close(descriptor)
                    throw RpcException(
                        ErrorCode.PROTOCOL,
                        "invalid companion TUN result: ${failure.describe()}",
                        failure,
                    )
                }
                if (token.isBlank()) {
                    close(descriptor)
                    throw RpcException(
                        ErrorCode.PROTOCOL,
                        "tekit-daemon returned an empty companion TUN token",
                    )
                }
                CompanionTunLease(descriptor, token)
            }
            is Frame.Failure -> {
                if (frame.error.code == ErrorCode.NOT_FOUND) {
                    null
                } else {
                    throw RpcException(frame.error.code, frame.error.message)
                }
            }
        }
    }

    /** The synchronous body; runs on the dedicated snapshot thread, never on a caller thread. */
    private fun openSnapshot(
        service: IDaemonService,
        taskId: Int,
    ): ParcelFileDescriptor? {
        val snapshot = arrayOfNulls<ParcelFileDescriptor>(1)
        val reply = try {
            service.openTaskSnapshot(taskId, snapshot)
        } catch (failure: RemoteException) {
            Log.w(TAG, "could not open the snapshot of task $taskId: ${failure.describe()}")
            return null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not open the snapshot of task $taskId: ${failure.describe()}", failure)
            return null
        }
        if (reply == null) {
            Log.w(TAG, "tekit-daemon sent a null snapshot frame for task $taskId")
            return null
        }
        val frame = try {
            FrameCodec.decode(reply)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not decode the snapshot frame of task $taskId: ${failure.describe()}")
            return null
        }
        return when (frame) {
            is Frame.Response -> snapshot[0]
            is Frame.Failure -> {
                if (frame.error.code != ErrorCode.NOT_FOUND) {
                    Log.w(TAG, "task $taskId has no snapshot: ${frame.error.code} ${frame.error.message}")
                }
                null
            }
        }
    }

    private suspend fun <P, R> exchange(
        method: Method<P, R>,
        params: P,
        timeoutMs: Long,
        send: (IDaemonService, String, IDaemonCallback) -> Unit,
    ): R {
        val service = daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
        val paramsJson = encodeJson(method.params, params).toString()
        val frame = awaitFrame(service, method.name, timeoutMs) { target, callback ->
            send(target, paramsJson, callback)
        }
        return when (frame) {
            is Frame.Response -> method.decodeResult(frame.result)
            is Frame.Failure -> throw RpcException(frame.error.code, frame.error.message)
        }
    }

    /** Waits for the one-shot callback frame of one oneway call on [service]. */
    private suspend fun awaitFrame(
        service: IDaemonService,
        name: String,
        timeoutMs: Long,
        send: (IDaemonService, IDaemonCallback) -> Unit,
    ): Frame {
        val reply = CompletableDeferred<Frame>()
        val callback = object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String?) {
                if (frame == null) {
                    reply.completeExceptionally(
                        RpcException(ErrorCode.PROTOCOL, "tekit-daemon sent a null frame"),
                    )
                    return
                }
                try {
                    reply.complete(FrameCodec.decode(frame))
                } catch (failure: Exception) {
                    reply.completeExceptionally(failure)
                }
            }
        }
        val binder = service.asBinder()
        val death = IBinder.DeathRecipient {
            reply.completeExceptionally(
                RpcException(ErrorCode.DISCONNECTED, "tekit-daemon died during $name"),
            )
        }
        try {
            binder.linkToDeath(death, 0)
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.DISCONNECTED,
                "tekit-daemon is already gone before $name",
                failure,
            )
        }
        return try {
            try {
                send(service, callback)
            } catch (failure: RemoteException) {
                throw RpcException(
                    ErrorCode.DISCONNECTED,
                    "tekit-daemon died before $name: ${failure.describe()}",
                    failure,
                )
            } catch (failure: RuntimeException) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    "could not send $name: ${failure.describe()}",
                    failure,
                )
            }
            withTimeoutOrNull(timeoutMs) { reply.await() }
                ?: throw RpcException(
                    ErrorCode.TIMEOUT,
                    "tekit-daemon did not answer $name within $timeoutMs ms",
                )
        } finally {
            binder.unlinkToDeath(death, 0)
        }
    }

    /** Sends one oneway call and requires a success frame. */
    private suspend fun awaitSuccess(
        name: String,
        send: (IDaemonService, IDaemonCallback) -> Unit,
    ) {
        val service = daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
        when (val frame = awaitFrame(service, name, TIMEOUT_MS, send)) {
            is Frame.Response -> Unit
            is Frame.Failure -> throw RpcException(frame.error.code, frame.error.message)
        }
    }

    /**
     * The App-side deadline for a profile call that has its own daemon timeout. [phases] counts the
     * daemon waits in the call (one for ensure, readiness and install for installSelf).
     */
    private fun profileRpcTimeout(daemonTimeoutMs: Long, phases: Int = 1): Long {
        val scaled = if (daemonTimeoutMs > Long.MAX_VALUE / phases) {
            Long.MAX_VALUE
        } else {
            daemonTimeoutMs * phases
        }
        return scaled.coerceAtMost(Long.MAX_VALUE - PROFILE_RPC_GRACE_MS) + PROFILE_RPC_GRACE_MS
    }

    private fun close(file: ParcelFileDescriptor) {
        try {
            file.close()
        } catch (failure: IOException) {
            Log.w(TAG, "could not close a call descriptor: ${failure.describe()}")
        }
    }

    private companion object {
        const val TAG = "DaemonClient"
        const val TIMEOUT_MS = 30_000L

        /** Lets the daemon return its own timeout result before the App stops waiting. */
        const val PROFILE_RPC_GRACE_MS = 30_000L

        /** The snapshot call returns a descriptor, not its bytes; a healthy daemon answers in ms. */
        const val SNAPSHOT_TIMEOUT_MS = 3_000L

        /** The companion TUN call also returns a descriptor; a healthy daemon answers in ms. */
        const val TUN_TIMEOUT_MS = 3_000L

        /** Covers the provider open retry and one main-user owner query. */
        const val OWNER_LOOKUP_TIMEOUT_MS = 5_000L

        /** A stream start always needs a callback; the collector learns about the end from EOF. */
        val NOOP_CALLBACK: IDaemonCallback = object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String?) = Unit
        }
    }
}
