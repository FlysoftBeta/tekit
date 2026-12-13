package app.tekit

import android.content.Context
import android.util.Log
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The App-side owner of product state and of the daemon session.
 *
 * Only the main process constructs it. It loads `app-state.json` once, publishes an immutable
 * [Snapshot] after every change, and drives the session handshake whenever [DaemonRegistry] gains a
 * daemon: `system.hello`, `system.status`, the current policy, then `system.permissions`. The App
 * never calls `system.policy` without a live daemon session.
 *
 * Managed APK install and uninstall run through [installApk] and [uninstall]; their progress and
 * result are published as [Snapshot.lastInstallMessage].
 */
class ProductRuntime(
    private val store: AppStateStore,
    private val appContext: Context,
) {
    data class Snapshot(
        val state: AppState,
        val daemonConnected: Boolean,
        val daemonStatus: DaemonStatus?,
        val permissions: PermissionSnapshot?,
        val statusText: String,
        val lastError: String?,
        val lastInstallMessage: String? = null,
    )

    fun interface Listener {
        fun onRuntimeChanged(snapshot: Snapshot)
    }

    internal val daemonClient = DaemonClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val daemonListener = DaemonRegistry.Listener { daemon -> onDaemonChanged(daemon) }
    private var handshakeJob: Job? = null
    private var started = false

    @Volatile
    var snapshot: Snapshot = Snapshot(
        state = AppState(),
        daemonConnected = false,
        daemonStatus = null,
        permissions = null,
        statusText = STATUS_DISCONNECTED,
        lastError = null,
    )
        private set

    val state: AppState get() = snapshot.state
    val daemonConnected: Boolean get() = snapshot.daemonConnected
    val daemonStatus: DaemonStatus? get() = snapshot.daemonStatus
    val lastError: String? get() = snapshot.lastError
    val lastInstallMessage: String? get() = snapshot.lastInstallMessage

    fun start() {
        if (started) return
        started = true
        var loadError: String? = null
        val loaded = try {
            store.load()
        } catch (failure: RuntimeException) {
            loadError = "读取 app-state.json 失败：${failure.describe()}"
            AppState()
        }
        snapshot = Snapshot(
            state = loaded,
            daemonConnected = false,
            daemonStatus = null,
            permissions = null,
            statusText = STATUS_DISCONNECTED,
            lastError = loadError,
        )
        DaemonRegistry.addListener(daemonListener)
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onRuntimeChanged(snapshot)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** Persists a change, publishes it and pushes the derived policy to a live daemon. Blocking I/O. */
    fun updateState(block: (AppState) -> AppState) {
        val next = try {
            store.update(block)
        } catch (failure: RuntimeException) {
            reportError("保存状态失败：${failure.describe()}")
            return
        }
        publish(snapshot.copy(state = next))
        pushPolicy(next.config.toDevicePolicy())
    }

    /** Re-runs the handshake; with no daemon it only re-publishes the disconnected state. */
    fun refresh() {
        val daemon = DaemonRegistry.daemon()
        if (daemon == null) {
            handshakeJob?.cancel()
            handshakeJob = null
            publish(
                snapshot.copy(
                    daemonConnected = false,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_DISCONNECTED,
                ),
            )
            return
        }
        handshakeJob?.cancel()
        handshakeJob = scope.launch { handshake(daemon) }
    }

    /** Runs `system.repair`; returns false without starting when no daemon session exists. */
    fun repairPermissions(): Boolean {
        val daemon = DaemonRegistry.daemon() ?: run {
            reportError("daemon 未连接，无法修复权限")
            return false
        }
        scope.launch {
            try {
                val repaired = daemonClient.call(Methods.SystemRepair, Unit)
                if (isCurrent(daemon)) {
                    publish(snapshot.copy(permissions = repaired, lastError = null))
                }
            } catch (failure: RpcException) {
                if (isCurrent(daemon)) {
                    reportError("修复权限失败：${failure.describe()}")
                }
            }
        }
        return true
    }

    /**
     * Installs one APK through the daemon. The caller waits; progress and the result are published
     * as [Snapshot.lastInstallMessage] and a failure is rethrown for the UI.
     */
    suspend fun installApk(file: File): MdmRow {
        requireDaemon()
        setInstallMessage("正在安装 APK…")
        return try {
            val row = ManagedApps.install(appContext, this, file)
            setInstallMessage("已安装 ${row.name}（${row.packageName}）")
            row
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            setInstallMessage("安装失败：${failure.describe()}")
            throw failure
        }
    }

    /** Uninstalls one managed package; the caller waits and a failure is rethrown for the UI. */
    suspend fun uninstall(packageName: String) {
        requireDaemon()
        setInstallMessage("正在卸载 $packageName…")
        try {
            ManagedApps.uninstall(this, packageName)
            setInstallMessage("已卸载 $packageName")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            setInstallMessage("卸载失败：${failure.describe()}")
            throw failure
        }
    }

    private fun onDaemonChanged(daemon: IDaemonService?) {
        handshakeJob?.cancel()
        handshakeJob = null
        if (daemon == null) {
            val wasConnected = snapshot.daemonConnected
            publish(
                snapshot.copy(
                    daemonConnected = false,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_DISCONNECTED,
                    lastError = if (wasConnected) null else snapshot.lastError,
                ),
            )
            return
        }
        publish(
            snapshot.copy(
                daemonConnected = true,
                daemonStatus = null,
                permissions = null,
                statusText = STATUS_CONNECTING,
            ),
        )
        handshakeJob = scope.launch { handshake(daemon) }
    }

    /**
     * Runs the hello/status pair of the initial handshake. The daemon publishes its App session only
     * after `BridgeProvider.attach()` returns, so a handshake started from inside that provider call
     * can see PERMISSION_DENIED or UNAVAILABLE for a few milliseconds. Both methods are idempotent;
     * retry only those two codes, up to [MAX_HANDSHAKE_RETRIES] times, 200 ms apart.
     */
    private suspend fun handshakeStatus(): DaemonStatus {
        var lastFailure: RpcException? = null
        for (attempt in 0..MAX_HANDSHAKE_RETRIES) {
            try {
                val hello = daemonClient.call(Methods.SystemHello, Unit)
                if (hello.protocolVersion != Endpoints.PROTOCOL_VERSION) {
                    throw RpcException(
                        ErrorCode.PROTOCOL,
                        "daemon protocol ${hello.protocolVersion} does not match ${Endpoints.PROTOCOL_VERSION}",
                    )
                }
                return daemonClient.call(Methods.SystemStatus, Unit)
            } catch (failure: RpcException) {
                if (!failure.code.isAttachRace()) throw failure
                lastFailure = failure
                if (attempt < MAX_HANDSHAKE_RETRIES) {
                    delay(HANDSHAKE_RETRY_DELAY_MS)
                }
            }
        }
        throw lastFailure ?: RpcException(ErrorCode.INTERNAL, "the daemon handshake made no attempt")
    }

    private suspend fun handshake(daemon: IDaemonService) {
        val status = try {
            handshakeStatus()
        } catch (failure: RpcException) {
            if (isCurrent(daemon)) {
                publish(
                    snapshot.copy(
                        daemonConnected = true,
                        daemonStatus = null,
                        permissions = null,
                        statusText = STATUS_HANDSHAKE_FAILED,
                        lastError = "连接 daemon 失败：${failure.describe()}",
                    ),
                )
            }
            return
        }
        var permissions: PermissionSnapshot? = null
        var failure: String? = null
        try {
            daemonClient.call(Methods.SystemPolicy, snapshot.state.config.toDevicePolicy())
        } catch (error: RpcException) {
            if (error.code != ErrorCode.UNKNOWN_METHOD) {
                failure = "推送策略失败：${error.describe()}"
            }
        }
        try {
            permissions = daemonClient.call(Methods.SystemPermissions, Unit)
        } catch (error: RpcException) {
            if (error.code != ErrorCode.UNKNOWN_METHOD) {
                failure = "读取权限状态失败：${error.describe()}"
            }
        }
        if (!isCurrent(daemon)) return
        publish(
            snapshot.copy(
                daemonConnected = true,
                daemonStatus = status,
                permissions = permissions,
                statusText = "daemon 已连接（${status.state}，pid ${status.pid}）",
                lastError = failure ?: status.lastError,
            ),
        )
    }

    private fun pushPolicy(policy: DevicePolicy) {
        val daemon = DaemonRegistry.daemon() ?: return
        scope.launch {
            try {
                daemonClient.call(Methods.SystemPolicy, policy)
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.UNKNOWN_METHOD && isCurrent(daemon)) {
                    reportError("推送策略失败：${failure.describe()}")
                }
            }
        }
    }

    private fun isCurrent(daemon: IDaemonService): Boolean =
        DaemonRegistry.daemon()?.asBinder() === daemon.asBinder()

    private fun requireDaemon() {
        if (DaemonRegistry.daemon() == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "teksystemd is not connected")
        }
    }

    private fun setInstallMessage(message: String) {
        publish(snapshot.copy(lastInstallMessage = message))
    }

    private fun reportError(message: String) {
        publish(snapshot.copy(lastError = message))
    }

    private fun publish(next: Snapshot) {
        snapshot = next
        listeners.forEach { listener ->
            try {
                listener.onRuntimeChanged(next)
            } catch (failure: RuntimeException) {
                Log.w(TAG, "a runtime listener failed: ${failure.describe()}")
            }
        }
    }

    private companion object {
        const val TAG = "ProductRuntime"
        const val STATUS_DISCONNECTED = "daemon 未连接"
        const val STATUS_CONNECTING = "正在连接 daemon…"
        const val STATUS_HANDSHAKE_FAILED = "daemon 已连接（握手失败）"
        const val MAX_HANDSHAKE_RETRIES = 3
        const val HANDSHAKE_RETRY_DELAY_MS = 200L
    }
}

private fun ErrorCode.isAttachRace(): Boolean =
    this == ErrorCode.PERMISSION_DENIED || this == ErrorCode.UNAVAILABLE
