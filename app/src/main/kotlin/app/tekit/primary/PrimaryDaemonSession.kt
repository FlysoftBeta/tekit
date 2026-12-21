package app.tekit.primary

import android.os.Process
import app.tekit.BuildConfig
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.bridge.IDaemonCallback
import app.tekit.ipc.DaemonVersionCheck
import app.tekit.ipc.daemonCallback
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The user-facing error when a daemon command requires a ready attachment. */
internal const val NEEDS_DAEMON = "需要 daemon/暂不可用"

/** Owns readiness for the Primary's current daemon attachment. */
internal class PrimaryDaemonSession(
    private val scope: CoroutineScope,
    private val readPolicy: () -> DevicePolicy?,
    private val onReady: (Attachment) -> Unit,
    private val attachments: StateFlow<Attachment?> = DaemonRegistry.attachments,
    private val createCallback: ((String?) -> Unit) -> IDaemonCallback = ::daemonCallback,
    private val appUid: Int = Process.myUid(),
) {
    sealed class State(val attachment: Attachment?) {
        data object Disconnected : State(null)
        class Connecting(attachment: Attachment) : State(attachment)
        class Failed(attachment: Attachment, val error: String) : State(attachment)
        class Stopping(attachment: Attachment) : State(attachment)
        data class Ready(
            val session: Attachment,
            val status: DaemonStatus,
            val readback: Readback,
            val dockTasks: PrimaryDockTasks,
            // Shared by snapshots of this ready session. A new handshake has its own lock.
            val readbackLock: Mutex = Mutex(),
        ) : State(session) {
            val permissions: PermissionSnapshot get() = readback.permissions
        }

        val statusText: String
            get() = when (this) {
                Disconnected -> "daemon 未连接"
                is Stopping -> "daemon 正在停止…"
                is Connecting -> "正在连接 daemon…"
                is Failed -> "daemon 握手失败"
                is Ready -> "daemon 已就绪（${status.state}，pid ${status.pid}）"
            }
    }

    /** Each completed readback can update the displayed error even when permissions match. */
    class Readback(val permissions: PermissionSnapshot, val error: String?)

    private val lock = Any()
    private val policyLock = Mutex()
    private val mutableState = MutableStateFlow<State>(State.Disconnected)
    val state = mutableState.asStateFlow()
    private var handshakeJob: Job? = null
    private var refreshJob: Job? = null
    private var started = false

    val current: State
        get() = state.value.takeIf { it.attachment === attachments.value } ?: State.Disconnected

    fun readyAttachment(): Attachment? = (current as? State.Ready)?.session

    fun hasLiveReadyAttachment(): Boolean {
        val attachment = readyAttachment() ?: return false
        return attachment.daemon.asBinder().isBinderAlive && readyAttachment() === attachment
    }

    fun requireReadyAttachment(): Attachment =
        readyAttachment() ?: throw RpcException(ErrorCode.UNAVAILABLE, NEEDS_DAEMON)

    fun readyDockTasks(): PrimaryDockTasks? = (current as? State.Ready)?.dockTasks

    val dockTaskSessions = state.map { readyDockTasks() }.distinctUntilChanged()

    val client = DaemonClient(::readyAttachment, ::readyAttachment, createCallback)

    /** Pins a deferred or multi-call operation to the session in which it started. */
    fun clientFor(attachment: Attachment): DaemonClient =
        DaemonClient({ attachment }, ::readyAttachment, createCallback)

    /** Pins one operation to the current ready attachment. */
    fun requireReadyClient(): DaemonClient = clientFor(requireReadyAttachment())

    fun start(): Job {
        synchronized(lock) { started = true }
        return scope.launch {
            attachments.collect {
                synchronized(lock) {
                    val attachment = attachments.value
                    if (mutableState.value.attachment !== attachment) beginHandshake(attachment)
                }
            }
        }
    }

    /** Starts a handshake, or lets the caller await the current attempt. */
    fun retry(): Job? = synchronized(lock) {
        if (!started) return@synchronized null
        val attachment = attachments.value
        if (mutableState.value.attachment === attachment) {
            if (mutableState.value is State.Stopping) return@synchronized null
            handshakeJob?.takeUnless { it.isCompleted }?.let { return@synchronized it }
        }
        beginHandshake(attachment)
    }

    /** Reads status and permissions on a ready attachment, or waits for its handshake. */
    fun refresh(): Job? = synchronized(lock) {
        val ready = current as? State.Ready ?: return@synchronized retry()
        refreshJob?.takeUnless { it.isCompleted }?.let { return@synchronized it }
        val job = scope.launch(start = CoroutineStart.LAZY) { refreshReady(ready) }
        refreshJob = job
        job.start()
        job
    }

    /** Requests a stop on the current ready attachment and updates its state after the reply. */
    suspend fun stop(reportError: (String, Attachment) -> Unit) {
        val attachment = requireReadyAttachment()
        try {
            clientFor(attachment).call(Methods.SystemStop, Unit)
        } catch (failure: RpcException) {
            if (readyAttachment() === attachment) {
                reportError("停止 daemon 失败：${failure.describe()}", attachment)
            }
            throw failure
        }
        synchronized(lock) {
            if (attachments.value !== attachment) return
            handshakeJob?.cancel()
            refreshJob?.cancel()
            mutableState.value = State.Stopping(attachment)
        }
    }

    /** Repairs permissions and publishes the readback on the ready session that requested it. */
    fun repairPermissions(): Job? {
        val ready = current as? State.Ready ?: return null
        return scope.launch {
            ready.readbackLock.withLock {
                try {
                    val permissions = readbackClient(ready).call(Methods.SystemRepair, Unit)
                    updateReady(ready) { it.copy(readback = Readback(permissions, null)) }
                } catch (failure: RpcException) {
                    updateReady(ready) {
                        it.copy(readback = Readback(it.permissions, "修复权限失败：${failure.describe()}"))
                    }
                }
            }
        }
    }

    private suspend fun refreshReady(ready: State.Ready) = ready.readbackLock.withLock {
        val rpc = readbackClient(ready)
        val status = try {
            readReadyStatus(rpc, ready.status.pid, ready.status.uid)
        } catch (failure: RpcException) {
            failRefresh(ready, failure, invalidStatus = failure.code == ErrorCode.PROTOCOL)
            return@withLock
        }
        try {
            val permissions = rpc.call(Methods.SystemPermissions, Unit)
            updateReady(ready) { it.copy(status = status, readback = Readback(permissions, status.lastError)) }
        } catch (failure: RpcException) {
            failRefresh(ready, failure)
        }
    }

    private fun failRefresh(ready: State.Ready, failure: RpcException, invalidStatus: Boolean = false) {
        val error = "刷新 daemon 状态失败：${failure.describe()}"
        updateReady(ready) {
            if (invalidStatus) State.Failed(it.session, error)
            else it.copy(readback = Readback(it.permissions, error))
        }
    }

    private fun readbackClient(ready: State.Ready): DaemonClient =
        DaemonClient({ ready.session }, { currentReadbackSession(ready)?.session }, createCallback)

    private fun currentReadbackSession(ready: State.Ready): State.Ready? =
        (current as? State.Ready)?.takeIf { it.readbackLock === ready.readbackLock }

    private fun updateReady(session: State.Ready, transform: (State.Ready) -> State) {
        synchronized(lock) {
            val ready = currentReadbackSession(session) ?: return
            mutableState.value = transform(ready)
        }
    }

    /** A queued writer reads the latest persisted policy when it reaches the wire. */
    suspend fun pushPolicy() {
        policyLock.withLock {
            val attachment = readyAttachment() ?: return@withLock
            val policy = readPolicy() ?: return@withLock
            try {
                clientFor(attachment).call(Methods.SystemPolicy, policy)
            } catch (failure: RpcException) {
                if (readyAttachment() === attachment) throw failure
            }
        }
    }

    private fun beginHandshake(attachment: Attachment?): Job? {
        handshakeJob?.cancel()
        refreshJob?.cancel()
        refreshJob = null
        if (attachment == null) {
            mutableState.value = State.Disconnected
            handshakeJob = null
            return null
        }
        val attempt = State.Connecting(attachment)
        mutableState.value = attempt
        val job = scope.launch(start = CoroutineStart.LAZY) { handshake(attachment, attempt) }
        handshakeJob = job
        job.start()
        return job
    }

    private suspend fun handshake(attachment: Attachment, attempt: State.Connecting) {
        val rpc = DaemonClient({ attachment }, { attachments.value }, createCallback)
        var stage = "连接 daemon 失败"
        try {
            val status = readHandshakeStatus(rpc)
            policyLock.withLock {
                if (current !== attempt) return@withLock
                stage = "推送策略失败"
                val policy = readPolicy()
                    ?: throw RpcException(ErrorCode.UNAVAILABLE, "产品记录未就绪")
                rpc.call(Methods.SystemPolicy, policy)
                stage = "读取权限状态失败"
                val permissions = rpc.call(Methods.SystemPermissions, Unit)
                val dockTasks = PrimaryDockTasks(attachment.generation, clientFor(attachment), client)
                val ready = State.Ready(attachment, status, Readback(permissions, status.lastError), dockTasks)
                if (finish(attempt, ready)) onReady(attachment)
            }
        } catch (failure: RpcException) {
            finish(attempt, State.Failed(attachment, "$stage：${failure.describe()}"))
        }
    }

    private fun finish(attempt: State.Connecting, result: State): Boolean = synchronized(lock) {
        if (current !== attempt) return@synchronized false
        mutableState.value = result
        true
    }

    /** The daemon can publish its App session only after the Provider replies to attach. */
    private suspend fun readHandshakeStatus(rpc: DaemonClient): DaemonStatus {
        repeat(HANDSHAKE_ATTEMPTS) { attempt ->
            try {
                val hello = rpc.call(Methods.SystemHello, Unit)
                requireVersion(hello.daemonVersion)
                if (hello.pid <= 0) {
                    throw RpcException(ErrorCode.PROTOCOL, "invalid daemon PID ${hello.pid} in system.hello")
                }
                return readReadyStatus(rpc, hello.pid, hello.uid)
            } catch (failure: RpcException) {
                if (attempt == HANDSHAKE_ATTEMPTS - 1 ||
                    (failure.code != ErrorCode.PERMISSION_DENIED && failure.code != ErrorCode.UNAVAILABLE)
                ) throw failure
                delay(HANDSHAKE_RETRY_DELAY_MS)
            }
        }
        error("the handshake requires at least one attempt")
    }

    private suspend fun readReadyStatus(rpc: DaemonClient, expectedPid: Int, expectedUid: Int): DaemonStatus {
        val status = rpc.call(Methods.SystemStatus, Unit)
        requireVersion(status.daemonVersion)
        if (status.pid != expectedPid || status.uid != expectedUid) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "daemon status reports PID ${status.pid} and UID ${status.uid}, " +
                    "expected PID $expectedPid and UID $expectedUid",
            )
        }
        if (!status.appConnected || status.appUid != appUid) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "daemon status reports appConnected=${status.appConnected} and appUid=${status.appUid}, " +
                    "expected a connection to Primary UID $appUid",
            )
        }
        if (status.state != DaemonState.SERVING && status.state != DaemonState.EXCLUSIVE) {
            throw RpcException(ErrorCode.PROTOCOL, "daemon status reports ${status.state}")
        }
        return status
    }

    private fun requireVersion(version: String) {
        if (!DaemonVersionCheck.matches(version)) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "daemon product version '$version' does not match '${BuildConfig.PRODUCT_VERSION}'",
            )
        }
    }

    private companion object {
        const val HANDSHAKE_ATTEMPTS = 4
        const val HANDSHAKE_RETRY_DELAY_MS = 200L
    }
}
