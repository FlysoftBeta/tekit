package app.tekit.primary

import android.content.Context
import android.util.Log
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.logs.LogDocument
import app.tekit.logs.LogFilter
import app.tekit.logs.LogLines
import app.tekit.logs.LogView
import app.tekit.primary.apps.ManagedApps
import app.tekit.primary.apps.OutsideFileInstallResult
import app.tekit.primary.apps.OutsideInstallObservation
import app.tekit.primary.apps.PackageVersion
import app.tekit.primary.apps.PendingInstalls
import app.tekit.primary.apps.PreparedInstall
import app.tekit.primary.apps.installOutsideFile
import app.tekit.primary.apps.observeOutsideInstall
import app.tekit.primary.mdm.AppListSync
import app.tekit.primary.update.SelfUpdate
import app.tekit.primary.update.UpdateRecovery
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.MdmApps
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.InstallerAppConfig
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnConfig
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.VpnStateSource
import java.io.File
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Assembles Primary services and publishes product state with daemon readiness.
 */
class ProductRuntime internal constructor(
    store: AppStateStore,
    private val appContext: Context,
    logBufferFile: File,
) {
    data class Snapshot(
        val state: AppState,
        val daemonGeneration: Long?,
        val daemonAttached: Boolean,
        val daemonStatus: DaemonStatus?,
        val permissions: PermissionSnapshot?,
        val statusText: String,
        val lastError: String?,
        val lastUpdateMessage: String? = null,
        val lastCompanionRemoveMessage: String? = null,
        val lastManagedProfileDeleteMessage: String? = null,
        val lastAppListMessage: String? = null,
    ) {
        val daemonReady: Boolean get() = daemonGeneration != null
    }

    /** The live capture state shown by the log screen. */
    data class LogsState(
        /** Changes with the stored lines and events; zero until the log buffer is open. */
        val revision: Long = 0,
        val collecting: Boolean = false,
        val lastError: String? = null,
    )

    private val appListSync = AppListSync()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guards every read-modify-write of [snapshot] and the publication that follows it. */
    private val publishLock = Any()

    private var updateSettleJob: Job? = null

    private val mutableSnapshot = MutableStateFlow(
        Snapshot(
            state = AppState(),
            daemonGeneration = null,
            daemonAttached = false,
            daemonStatus = null,
            permissions = null,
            statusText = STATUS_DISCONNECTED,
            lastError = null,
        ),
    )
    val snapshotFlow: StateFlow<Snapshot> = mutableSnapshot.asStateFlow()
    val snapshot: Snapshot get() = snapshotFlow.value

    private val record = PrimaryState(
        store = store,
        scope = scope,
        readPublished = { snapshot.state },
        publish = ::publishState,
        reportError = { reportError(it) },
    )
    private val daemonSession: PrimaryDaemonSession = PrimaryDaemonSession(
        scope = scope,
        readPolicy = { if (record.loaded) state.config.toDevicePolicy() else null },
        onReady = { attachment -> companionSetup.onDaemonReady(attachment) },
    )
    private val companionSetup = PrimaryCompanionSetup(scope, record, daemonSession, ::reportError)
    private val display = DisplayTrials(
        readySession = ::readyDisplaySession,
        readDisplay = { state.display },
        updateDisplay = { update -> persistState { state -> state.copy(display = update(state.display)) } },
    )
    private val vpn = PrimaryVpn(scope, record) { reportError(it) }
    private val logCapture = PrimaryLogs(appContext, logBufferFile, scope, daemonSession) { state }

    internal val daemonClient: DaemonClient get() = daemonSession.client

    internal fun readyDaemonClient(): DaemonClient = daemonSession.clientFor(requireDaemon())

    /** The capture state; the log screen collects this. */
    val logs: StateFlow<LogsState> get() = logCapture.state

    /** True once the product record is loaded. */
    val configLoaded: Boolean get() = record.loaded

    val state: AppState get() = snapshot.state
    val daemonReady: Boolean get() = daemonSession.readyAttachment() != null
    val daemonAttached: Boolean get() = daemonSession.attached
    val lastError: String? get() = snapshot.lastError
    val lastUpdateMessage: String? get() = snapshot.lastUpdateMessage
    val lastCompanionRemoveMessage: String? get() = snapshot.lastCompanionRemoveMessage
    val lastManagedProfileDeleteMessage: String? get() = snapshot.lastManagedProfileDeleteMessage
    val lastAppListMessage: String? get() = snapshot.lastAppListMessage

    /** The VPN snapshot most recently published to [VpnStateSource]. */
    val vpnConfig: StateFlow<VpnConfig?> = vpn.config

    /** The VPN service's state; the service owns it and the App only observes it. */
    val vpnState: StateFlow<VpnState> get() = VpnController.state
    val kernelReload: StateFlow<KernelReloadState> get() = VpnController.kernelReload

    /** Loads the initial snapshot and starts the Primary's background observations. */
    fun start() {
        record.start { loaded ->
            if (loaded) {
                vpn.observeStops()
                recoverUpdate()
            }
            observeDaemonSession()
            daemonSession.start()
            logCapture.start()
        }
    }

    /** Loads the record and processes the optional installer appConfig before displaying settings. */
    internal suspend fun prepareSettings(encoded: String?): String? =
        withContext(Dispatchers.IO) {
            val applied = try {
                record.saveInstallerConfigIfEligible {
                    if (encoded.isNullOrEmpty()) return@saveInstallerConfigIfEligible null
                    try {
                        InstallerAppConfig.decode(encoded)
                    } catch (_: IllegalArgumentException) {
                        Log.e(TAG, "invalid installer appConfig")
                        null
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                val message = "保存安装配置失败：${failure.describe()}"
                reportError(message)
                return@withContext message
            }
            if (!record.loaded) return@withContext snapshot.lastError ?: "产品记录未就绪"
            if (applied) {
                Log.i(TAG, "applied the installer appConfig")
                scope.launch { pushCurrentPolicy() }
                scope.launch { logCapture.applyConfig() }
            }
            null
        }

    /**
     * Persists a state change, publishes it and pushes the derived policy to a live daemon.
     */
    fun updateState(block: (AppState) -> AppState) {
        try {
            persistState(block)
        } catch (failure: RuntimeException) {
            reportError("保存状态失败：${failure.describe()}")
            return
        }
        scope.launch { pushCurrentPolicy() }
    }

    /**
     * Applies a state change and publishes it, throwing when the Primary's store write fails.
     *
     * A caller that must not continue without the record (a self update) uses this instead of
     * [updateState], which only reports the failure. Performs blocking I/O.
     */
    internal fun persistState(block: (AppState) -> AppState): AppState = record.persist(block)

    /** Persists the config and reconciles device policy when the Primary session is ready. */
    suspend fun updateConfig(block: (AppConfig) -> AppConfig): AppState {
        val next = try {
            record.persistConfig(block)
        } catch (failure: RuntimeException) {
            val message = "保存配置失败：${failure.describe()}"
            reportError(message)
            throw IllegalStateException(message, failure)
        }
        scope.launch {
            pushCurrentPolicy()
            logCapture.applyConfig()
        }.join()
        return next
    }

    /** Runs one business RPC through the ready Primary session. */
    suspend fun <P, R> daemonCall(method: Method<P, R>, params: P): R {
        try {
            return daemonClient.call(method, params)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.UNAVAILABLE) {
                throw RpcException(failure.code, NEEDS_DAEMON, failure)
            }
            throw failure
        }
    }

    /** Requests a deliberate daemon stop on the current Primary session. */
    suspend fun stopDaemon() {
        val attachment = requireDaemon()
        try {
            daemonSession.clientFor(attachment).call(Methods.SystemStop, Unit)
            daemonSession.markStopping(attachment)
        } catch (failure: RpcException) {
            reportError("停止 daemon 失败：${failure.describe()}")
            throw failure
        }
    }

    internal suspend fun displayBaseline(generation: Long): DisplayBaseline? =
        withContext(Dispatchers.IO) { display.baseline(generation) }

    internal suspend fun tryDisplayDensity(
        baseline: DisplayBaseline,
        targetDensity: Int,
    ): AppliedDisplayTrial = withContext(Dispatchers.IO) { display.start(baseline, targetDensity) }

    /** Settles the command even if its window closes while the daemon is replying. */
    internal suspend fun confirmDisplayTrial(trial: AppliedDisplayTrial): Boolean =
        withContext(NonCancellable + Dispatchers.IO) { display.confirm(trial) }

    internal suspend fun cancelDisplayTrial(trial: AppliedDisplayTrial): Boolean =
        withContext(NonCancellable + Dispatchers.IO) { display.cancel(trial) }

    internal fun cancelDisplayTrialOnExit(trial: AppliedDisplayTrial) {
        scope.launch {
            try {
                cancelDisplayTrial(trial)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not cancel the display trial: ${failure.describe()}")
            }
        }
    }

    private fun readyDisplaySession(): DisplayTrialSession? {
        val attachment = daemonSession.readyAttachment() ?: return null
        val client = daemonSession.clientFor(attachment)
        return object : DisplayTrialSession {
            override val generation = attachment.generation
            override fun isCurrent(): Boolean = client.isAvailable()

            override suspend fun measureBaseline(): Int? {
                val density = try {
                    call(
                        Methods.DisplayBaseline,
                        DisplayBaselineParams(measure = true),
                        "读取显示基准失败",
                    ).density
                } catch (_: RpcException) {
                    return null
                }
                if (density > 0) return density
                reportError("daemon 返回的显示基准无效：$density", attachment)
                return null
            }

            override suspend fun tryDensity(targetDensity: Int): Int =
                call(Methods.DisplayTry, DisplayDensityParams(targetDensity), "调整显示密度失败").previousDensity

            override suspend fun confirm() = call(Methods.DisplayConfirm, Unit, "确认显示密度失败")

            override suspend fun cancel() = call(Methods.DisplayCancel, Unit, "取消显示密度调整失败")

            private suspend fun <P, R> call(method: Method<P, R>, params: P, error: String): R =
                try {
                    client.call(method, params)
                } catch (failure: RpcException) {
                    reportError("$error：${failure.describe()}", attachment)
                    throw failure
                }
        }
    }

    /** Runs a handshake or refreshes a ready daemon session. */
    fun refresh() {
        daemonSession.refresh()
    }

    fun startVpn() = vpn.setWanted(true)

    fun disableVpn() = vpn.setWanted(false)

    internal suspend fun withVpnIntent(action: (Boolean) -> Unit) = vpn.withIntent(action)

    fun reloadVpn() {
        VpnController.reload(appContext)
    }

    fun captureLogNow() = logCapture.captureLogNow()

    fun clearLogs() = logCapture.clearLogs()

    suspend fun logView(filter: LogFilter): LogView = logCapture.logView(filter)

    val logLines: LogLines get() = logCapture.logLines

    internal fun logDocument(eventId: Long): LogDocument? = logCapture.logDocument(eventId)

    fun setLogFilter(filter: LogFilter) {
        persistState { it.copy(logFilter = filter) }
    }

    /** Republishes the VPN configuration after a change in [PendingInstalls]. */
    internal fun refreshVpnConfig() {
        synchronized(publishLock) {
            if (record.loaded) vpn.refreshConfig(state)
        }
    }

    /** Runs `system.repair`; returns false without starting when no daemon session exists. */
    fun repairPermissions(): Boolean {
        val attachment = daemonSession.readyAttachment() ?: run {
            reportError("daemon 未就绪，无法修复权限")
            return false
        }
        scope.launch {
            try {
                val repaired = daemonSession.clientFor(attachment).call(Methods.SystemRepair, Unit)
                daemonSession.updatePermissions(attachment, repaired)
                publish {
                    if (daemonSession.readyAttachment() === attachment) it.copy(lastError = null) else it
                }
            } catch (failure: RpcException) {
                reportError("修复权限失败：${failure.describe()}", attachment)
            }
        }
        return true
    }

    /**
     * Opens [component] through the daemon, which starts it as uid 1000 with `am start -W`. A
     * process without an ActivityManager ProcessRecord cannot start an activity itself.
     *
     * A missing daemon or a daemon without `system.startActivity` becomes [NEEDS_DAEMON].
     */
    suspend fun startOemActivity(component: String) {
        daemonCall(Methods.SystemStartActivity, StartActivityParams(component))
    }

    /**
     * Fetches the OEM application list, uploads its gzip payload for `mdm.appListPlan` and returns
     * the changes it would make. Nothing is written; the outcome is published as
     * [Snapshot.lastAppListMessage] and a failure is rethrown for the UI.
     */
    suspend fun appListPlan(): AppListPlan =
        try {
            val plan = appListSync.plan(this)
            publish {
                it.copy(
                    lastError = null,
                    lastAppListMessage = "应用列表：${plan.synced} 条，待变更 ${plan.entries.size} 项",
                )
            }
            plan
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            failAppList("读取应用列表失败", failure)
            throw failure
        } catch (failure: Exception) {
            val error = RpcException(ErrorCode.INTERNAL, failure.describe(), failure)
            failAppList("读取应用列表失败", error)
            throw error
        }

    /**
     * Applies the selected changes of [plan] with `mdm.appListApply`; the list is uploaded again
     * with the keep set of the current state. The result is published as
     * [Snapshot.lastAppListMessage] and a failure is rethrown for the UI.
     */
    suspend fun appListApply(
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult =
        try {
            val result = appListSync.apply(this, plan, selected)
            publish {
                it.copy(
                    lastError = null,
                    lastAppListMessage =
                        "应用列表已更新：新增 ${result.inserted}、更新 ${result.updated}、" +
                            "删除 ${result.deleted}，目录共 ${result.rows} 行",
                )
            }
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            failAppList("更新系统应用失败", failure)
            throw failure
        } catch (failure: Exception) {
            val error = RpcException(ErrorCode.INTERNAL, failure.describe(), failure)
            failAppList("更新系统应用失败", error)
            throw error
        }

    /**
     * Replaces the persisted application-list blocklist.
     *
     * The packages are trimmed, blank entries are dropped, duplicates removed and the result sorted,
     * so the stored list is stable. Blocking I/O: the caller runs this off the main thread.
     */
    suspend fun updateAppListBlocklist(packages: Set<String>) {
        val normalized = packages
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .sorted()
        persistState { state -> state.copy(appListBlocklist = normalized) }
    }

    /** Reads the Main User version for an install preview. */
    internal suspend fun observeOutsideInstall(packageName: String): OutsideInstallObservation =
        try {
            daemonClient.call(Methods.MdmApps, Unit).observeOutsideInstall(packageName)
        } catch (_: RpcException) {
            OutsideInstallObservation.Unknown
        }

    /** Refreshes the catalogue and settles install claims on the current ready session. */
    internal suspend fun refreshAppsCatalogue(): MdmApps? {
        val attachment = daemonSession.readyAttachment() ?: return null
        val daemon = daemonSession.clientFor(attachment)
        val catalogue = withContext(Dispatchers.IO) { ManagedApps.readCatalogue(this@ProductRuntime, daemon) }
        return catalogue.takeIf { daemon.isAvailable() }
    }

    internal suspend fun registerOutsidePackage(prepared: PreparedInstall, acceptUnknownVersion: Boolean) {
        ManagedApps.register(this, prepared, acceptUnknownVersion, readyDaemonClient())
    }

    internal suspend fun deleteOutsideRegistration(packageName: String) {
        ManagedApps.deleteRegistration(this, packageName, readyDaemonClient())
    }

    internal suspend fun installOutsidePackage(
        prepared: PreparedInstall,
        selected: Set<String>,
        current: PackageVersion?,
    ): OutsideFileInstallResult = installOutsideFile(
        prepared.base.packageName,
        current,
        alwaysRunApps = { state.config.alwaysRunApps },
    ) {
        ManagedApps.install(this, prepared, selected, readyDaemonClient())
    }

    internal suspend fun uninstallOutsidePackage(packageName: String) {
        ManagedApps.uninstall(this, packageName, readyDaemonClient())
    }

    /**
     * Replaces the main Companion and the managed App with the APK in [file] through
     * `update.install`. The caller waits; the result is published as
     * [Snapshot.lastUpdateMessage] and a failure is rethrown for the UI.
     *
     * [file] is the composite update package or its first volume. [nextVolume] is asked for each
     * following volume the zstd stream needs and returns the file the user picked. The persisted
     * `update` record is written by [SelfUpdate] before the daemon call, so a process death caused
     * by replacing the managed App is recovered on the next start.
     */
    suspend fun updateSelf(
        file: File,
        nextVolume: suspend (number: Int) -> File,
    ): UpdateStatus {
        val daemon = readyDaemonClient()
        setUpdateMessage("正在安装主侧与当前 App 的更新…")
        return try {
            val status = SelfUpdate.installPackage(appContext, this, file, nextVolume, daemon)
            setUpdateMessage(updateStatusMessage(status))
            status
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            // An executed request keeps INSTALLING; the message must not claim it definitely failed.
            val prefix = if (failure.code.mayHaveExecuted) "更新结果未知" else "更新失败"
            setUpdateMessage("$prefix：${failure.describe()}")
            if (failure.code.mayHaveExecuted) {
                recoverUpdate()
            }
            throw failure
        } catch (failure: Exception) {
            setUpdateMessage("更新失败：${failure.describe()}")
            throw failure
        }
    }

    /** Saves manual-only setup and asks the daemon to remove and confirm the Main User Companion. */
    suspend fun removeCompanion(): CompanionRemoveResult {
        setCompanionRemoveMessage("正在移除主侧 Companion…")
        return try {
            val result = companionSetup.remove()
            setCompanionRemoveMessage(companionRemoveMessage(result))
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val message = if (failure.isMaintenanceOutcomeUnknown()) {
                "无法确认主侧 Companion 的移除结果。请检查主用户的应用状态，再按需重试"
            } else {
                "移除主侧 Companion 失败"
            }
            setCompanionRemoveMessage("$message：${failure.describe()}")
            throw failure
        }
    }

    /** Persists the setup intent and drives it through a successful Primary handshake. */
    suspend fun retryCompanionSetup(): Boolean = companionSetup.retry()

    /**
     * Asks the daemon to delete its managed profile. Android can stop the Primary during deletion.
     * Progress and any received result are published as [Snapshot.lastManagedProfileDeleteMessage].
     */
    suspend fun deleteManagedProfile(): ManagedProfileDeleteResult {
        setManagedProfileDeleteMessage("正在删除 managed profile…")
        return try {
            val result = daemonClient.call(Methods.ManagedProfileDelete, Unit)
            setManagedProfileDeleteMessage(managedProfileDeleteMessage(result))
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val message = if (failure.isMaintenanceOutcomeUnknown()) {
                "无法确认 managed profile 的删除结果。请在 Android 设置中检查资料状态，再按需重试"
            } else {
                "删除 managed profile 失败"
            }
            setManagedProfileDeleteMessage("$message：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Settles an update record left open by a previous process.
     *
     * Only the installed managed App version proves a completed installation update; an
     * `INSTALLING` record stays open for [UpdateRecovery.SETTLE_GRACE_MS], which covers the
     * daemon's install budget for the main Companion and the managed App. The check runs after
     * the state load, on daemon attach and once the grace deadline passes.
     */
    private fun recoverUpdate() {
        val settled =
            try {
                UpdateRecovery.settle(
                    current = snapshot.state.update,
                    installedVersionCode = SelfUpdate.installedVersionCode(appContext),
                    now = System.currentTimeMillis(),
                )
            } catch (failure: RuntimeException) {
                reportError("读取更新状态失败：${failure.describe()}")
                return
            }
        if (settled == null) {
            scheduleUpdateSettle()
            return
        }
        val persisted =
            try {
                persistState { state -> state.copy(update = settled) }
            } catch (failure: RuntimeException) {
                reportError("保存更新状态失败：${failure.describe()}")
                return
            }
        when (persisted.update.phase) {
            UpdatePhase.COMPLETE ->
                setUpdateMessage(
                    "主侧与当前 App 更新已完成（版本 ${persisted.update.targetVersionCode}）",
                )
            UpdatePhase.FAILED ->
                setUpdateMessage("更新失败：${persisted.update.detail ?: "更新未生效"}")
            else -> scheduleUpdateSettle()
        }
    }

    /** Wakes [recoverUpdate] when an open install's grace deadline passes. */
    private fun scheduleUpdateSettle() {
        val update = snapshot.state.update
        if (update.phase != UpdatePhase.INSTALLING || update.startedAt <= 0) return
        val remaining = update.startedAt + UpdateRecovery.SETTLE_GRACE_MS - System.currentTimeMillis()
        if (remaining <= 0) return
        updateSettleJob?.cancel()
        updateSettleJob = scope.launch {
            delay(remaining)
            recoverUpdate()
        }
    }

    private fun observeDaemonSession() {
        scope.launch {
            var previousReady: PrimaryDaemonSession.State.Ready? = null
            var previousAttachment: Attachment? = null
            daemonSession.state.collect {
                val session = synchronized(publishLock) {
                    val current = daemonSession.current
                    val ready = current as? PrimaryDaemonSession.State.Ready
                    val generation = ready?.session?.generation
                    val lastError = when {
                        current is PrimaryDaemonSession.State.Failed ->
                            if (record.loaded) current.error else snapshot.lastError ?: current.error
                        ready != null && (
                            generation != snapshot.daemonGeneration || ready.status != snapshot.daemonStatus ||
                                ready.refreshError != previousReady?.refreshError
                            ) -> ready.refreshError ?: ready.status.lastError
                        else -> snapshot.lastError
                    }
                    mutableSnapshot.value = snapshot.copy(
                        daemonGeneration = generation,
                        daemonAttached = current.attachment != null,
                        daemonStatus = ready?.status,
                        permissions = ready?.permissions,
                        statusText = current.statusText,
                        lastError = lastError,
                    )
                    current
                }
                val ready = session as? PrimaryDaemonSession.State.Ready
                if (ready?.session !== previousReady?.session) {
                    logCapture.onDaemonChanged()
                }
                previousReady = ready
                if (session.attachment !== previousAttachment) {
                    previousAttachment = session.attachment
                    if (previousAttachment != null && record.loaded) recoverUpdate()
                }
            }
        }
    }

    private suspend fun pushCurrentPolicy() {
        try {
            daemonSession.pushPolicy()
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.DISCONNECTED) {
                reportError("推送策略失败：${failure.describe()}")
            }
        }
    }

    private fun requireDaemon(): Attachment =
        daemonSession.readyAttachment() ?: throw RpcException(ErrorCode.UNAVAILABLE, NEEDS_DAEMON)

    private fun setUpdateMessage(message: String) {
        publish { it.copy(lastUpdateMessage = message) }
    }

    private fun setCompanionRemoveMessage(message: String) {
        publish { it.copy(lastCompanionRemoveMessage = message) }
    }

    private fun setManagedProfileDeleteMessage(message: String) {
        publish { it.copy(lastManagedProfileDeleteMessage = message) }
    }

    /** Publishes one application-list failure as both the status message and the last error. */
    private fun failAppList(prefix: String, failure: Throwable) {
        val message = "$prefix：${failure.describe()}"
        publish { it.copy(lastError = message, lastAppListMessage = message) }
    }

    private fun updateStatusMessage(status: UpdateStatus): String {
        val phase =
            when (status.phase) {
                UpdatePhase.IDLE -> "更新空闲"
                UpdatePhase.INSTALLING ->
                    "正在安装主侧与当前 App（目标版本 ${status.targetVersionCode}）"
                UpdatePhase.INSTALLED ->
                    "已安装主侧与当前 App（目标版本 ${status.targetVersionCode}），等待 daemon 重启"
                UpdatePhase.COMPLETE ->
                    "主侧与当前 App 更新已完成（版本 ${status.targetVersionCode}）"
                UpdatePhase.FAILED -> "更新失败（目标版本 ${status.targetVersionCode}）"
            }
        val detail = status.detail?.takeIf { it.isNotBlank() }
        return if (detail == null) phase else "$phase：$detail"
    }

    private fun companionRemoveMessage(result: CompanionRemoveResult): String =
        when {
            result.failures.isEmpty() -> "主侧 Companion 已移除"
            result.failures.any { it.error.code == ErrorCode.TIMEOUT } ->
                "主侧 Companion 的移除结果未确认"
            else -> "主侧 Companion 移除未完成，${result.failures.size} 项失败"
        }

    private fun managedProfileDeleteMessage(result: ManagedProfileDeleteResult): String =
        when {
            result.failures.isEmpty() -> "managed profile 已删除"
            result.failures.any { it.error.code == ErrorCode.TIMEOUT } ->
                "managed profile 的删除结果未确认"
            else -> "managed profile 删除未完成，${result.failures.size} 项失败"
        }

    private fun reportError(message: String, attachment: Attachment? = null) {
        publish {
            if (attachment == null || daemonSession.readyAttachment() === attachment) {
                it.copy(lastError = message)
            } else {
                it
            }
        }
    }

    private fun publishState(state: AppState, initial: Boolean) {
        synchronized(publishLock) {
            val previous = snapshot.state
            mutableSnapshot.value = snapshot.copy(state = state)
            vpn.onStatePublished(previous, state, initial)
        }
    }

    private fun publish(transform: (Snapshot) -> Snapshot) {
        synchronized(publishLock) {
            mutableSnapshot.value = transform(snapshot)
        }
    }

    companion object {
        /** One readable line for "there is no daemon that can serve this method". */
        const val NEEDS_DAEMON = "需要 daemon/暂不可用"

        private const val TAG = "ProductRuntime"
        private const val STATUS_DISCONNECTED = "daemon 未连接"
    }
}

private fun Exception.isMaintenanceOutcomeUnknown(): Boolean =
    this is RpcException && (code.mayHaveExecuted || code == ErrorCode.PROTOCOL)
