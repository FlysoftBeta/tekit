package app.tekit.maintenance

import android.util.Log
import androidx.annotation.StringRes
import app.tekit.ActivationAttempts
import app.tekit.DaemonRegistry
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.bridge.IDaemonService
import app.tekit.catalog.AppListSync
import app.tekit.catalog.SystemApp
import app.tekit.catalog.SystemAppBlocklist
import app.tekit.catalog.SystemApps
import app.tekit.install.PackageOperations
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface AppListUpdateState {
    data object Idle : AppListUpdateState
    data object Planning : AppListUpdateState
    data class Review(val plan: AppListPlan) : AppListUpdateState
    data object Applying : AppListUpdateState
    data class Done(val message: String) : AppListUpdateState
    data class Failed(val message: String) : AppListUpdateState

    val active: Boolean
        get() = this == Planning || this is Review || this == Applying
}

internal data class PackageMaintenanceState(
    val busy: Boolean = false,
    val systemBusy: Set<String> = emptySet(),
    val appListUpdate: AppListUpdateState = AppListUpdateState.Idle,
    val blocklistError: String? = null,
    val catalogueRevision: Long = 0,
    val teardownFailures: TeardownResult? = null,
)

/** Runs confirmed package and maintenance actions on the App runtime's scope. */
internal class PackageMaintenance(
    private val runtime: ProductRuntime,
    private val scope: CoroutineScope,
) {
    private val context get() = runtime.appContext
    private val appListSync = AppListSync(context)
    private val mutableState = MutableStateFlow(PackageMaintenanceState())
    val state = mutableState.asStateFlow()

    fun uninstall(packageName: String) {
        runAction {
            try {
                withContext(Dispatchers.IO) { runtime.installOperations.uninstall(packageName) }
                runtime.showOperationMessage(context.getString(R.string.msg_uninstall_succeeded, packageName))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                runtime.showOperationMessage(context.getString(R.string.msg_uninstall_failed, failure.describe()))
            }
        }
    }

    fun installSystemApp(app: SystemApp, update: Boolean = false) {
        val success = if (update) R.string.msg_system_app_updated else R.string.msg_system_app_installed
        changeSystemApp(app, success, R.string.msg_system_app_install_failed) {
            SystemApps.install(context.applicationContext, runtime, app)
        }
    }

    fun uninstallSystemApp(app: SystemApp) {
        changeSystemApp(app, R.string.msg_system_app_uninstalled, R.string.msg_system_app_uninstall_failed) {
            SystemApps.uninstall(runtime, app.row.packageName)
        }
    }

    private fun changeSystemApp(
        app: SystemApp,
        @StringRes success: Int,
        @StringRes error: Int,
        change: suspend () -> Unit,
    ) {
        if (!runtime.daemonConnected) {
            runtime.showOperationMessage(ProductRuntime.NEEDS_DAEMON)
            return
        }
        val packageName = app.row.packageName
        val name = app.row.name.ifBlank { packageName }
        runAction(setOf(packageName)) {
            try {
                withContext(Dispatchers.IO) { change() }
                runtime.showOperationMessage(context.getString(success, name))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                runtime.showOperationMessage(context.getString(error, name, failure.describe()))
            } finally {
                catalogueChanged()
            }
        }
    }

    fun startAppListUpdate() {
        if (runtime.consoleOperationBusy || state.value.appListUpdate.active) return
        if (!runtime.daemonConnected) {
            publishList(AppListUpdateState.Failed(context.getString(R.string.apps_update_list_daemon_required)))
            return
        }
        publishList(AppListUpdateState.Planning)
        scope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    catalogueRequest("读取应用列表失败") { appListSync.plan(runtime) }
                }
                if (plan.entries.isEmpty()) applyAppListPlan(plan, emptyList())
                else publishList(AppListUpdateState.Review(plan))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                failAppList(failure)
            }
        }
    }

    fun blockSystemApp(packageName: String) = changeBlocklist(packageName, R.string.apps_system_block_failed) {
        SystemAppBlocklist.block(runtime, packageName)?.let {
            context.getString(R.string.apps_system_blocklist_cleanup_failed, "$packageName：$it")
        }
    }

    fun unblockSystemApp(packageName: String) = changeBlocklist(packageName, R.string.apps_system_unblock_failed) {
        SystemAppBlocklist.unblock(runtime, packageName)
        null
    }

    private fun changeBlocklist(
        packageName: String,
        @StringRes errorMessage: Int,
        change: suspend () -> String?,
    ) {
        if (state.value.appListUpdate.active || !runtime.daemonConnected) return
        runAction(setOf(packageName)) {
            publishBlocklistError(null)
            val error = try {
                withContext(Dispatchers.IO) { runtime.withPackageMutation { change() } }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                context.getString(errorMessage, packageName, failure.describe())
            } finally {
                catalogueChanged()
            }
            publishBlocklistError(error)
        }
    }

    fun applyAppList(plan: AppListPlan, selected: Set<AppListChangeKey>) {
        val review = state.value.appListUpdate as? AppListUpdateState.Review ?: return
        if (review.plan === plan) applyAppListPlan(plan, selected.toList())
    }

    private fun applyAppListPlan(plan: AppListPlan, selected: List<AppListChangeKey>) {
        if (runtime.consoleOperationBusy) {
            publishList(AppListUpdateState.Failed(context.getString(R.string.apps_update_list_busy)))
            return
        }
        publishList(AppListUpdateState.Applying)
        runAction {
            try {
                val (result, cleanupErrors) = withContext(Dispatchers.IO) {
                    catalogueRequest("更新系统应用失败") {
                        runtime.withPackageMutation {
                            val synced = appListSync.apply(runtime, plan, selected)
                            synced to SystemAppBlocklist.enforce(runtime)
                        }
                    }
                }
                publishList(AppListUpdateState.Done(context.getString(
                    R.string.apps_update_list_synced, result.inserted, result.updated, result.deleted,
                )))
                publishBlocklistError(cleanupErrors.takeIf { it.isNotEmpty() }?.let {
                    context.getString(R.string.apps_system_blocklist_cleanup_failed, it.joinToString("\n"))
                })
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                failAppList(failure)
            } finally {
                catalogueChanged()
            }
        }
    }

    private suspend fun <T> catalogueRequest(operation: String, request: suspend () -> T): T =
        try {
            request().also { runtime.reportError(null) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val error = failure as? RpcException ?: RpcException(ErrorCode.INTERNAL, failure.describe(), failure)
            runtime.reportError("$operation：${error.describe()}")
            throw error
        }

    fun dismissAppListUpdate(plan: AppListPlan) {
        val review = state.value.appListUpdate as? AppListUpdateState.Review
        if (review?.plan === plan) {
            publishList(AppListUpdateState.Done(context.getString(R.string.apps_update_list_cancelled)))
        }
    }

    fun stopDaemon() {
        runAction {
            try {
                withContext(Dispatchers.IO) { runtime.stopDaemon() }
                runtime.showOperationMessage(context.getString(R.string.msg_daemon_stopped))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                runtime.showOperationMessage(failure.message ?: context.getString(R.string.msg_daemon_stop_failed))
            }
        }
    }

    fun teardown() {
        if (!runtime.daemonConnected) {
            runtime.showOperationMessage(context.getString(R.string.msg_teardown_needs_daemon))
            return
        }
        runAction {
            try {
                val execution = withContext(Dispatchers.IO) {
                    PackageOperations.withLock { runTeardown(TeardownRequest.params(runtime.state)) }
                }
                when {
                    execution.result.failures.isNotEmpty() -> {
                        mutableState.update { it.copy(teardownFailures = execution.result) }
                    }
                    execution.selfRemovalPending -> {
                        legacyRemovalPending = true
                        runtime.showOperationMessage(context.getString(R.string.msg_teardown_running))
                    }
                    else -> runtime.showOperationMessage(context.getString(R.string.msg_teardown_complete))
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                val message = if (failure is RpcException && failure.code.mayHaveExecuted) {
                    R.string.msg_teardown_unknown
                } else {
                    R.string.msg_uninstall_failed
                }
                runtime.showOperationMessage(context.getString(message, failure.describe()))
            }
        }
    }

    fun teardownFromActionKey(daemon: IDaemonService) {
        scope.launch(Dispatchers.IO) {
            runtime.awaitInitialState()
            try {
                PackageOperations.withLock {
                    val plan = TeardownRequest.actionKeyParams(runtime.state) ?: return@withLock
                    val execution = runTeardown(plan, expectedDaemon = daemon)
                    if (execution.result.failures.isNotEmpty()) {
                        mutableState.update { it.copy(teardownFailures = execution.result) }
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Action Key teardown failed: ${failure.describe()}", failure)
            }
        }
    }

    /** Executes the package snapshot selected under the shared lock. */
    private suspend fun runTeardown(
        plan: TeardownParams,
        expectedDaemon: IDaemonService? = null,
    ): TeardownExecution {
        runtime.requireDaemon()
        val daemon = DaemonRegistry.daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, ProductRuntime.NEEDS_DAEMON)
        if (expectedDaemon != null && daemon.asBinder() != expectedDaemon.asBinder()) {
            throw RpcException(ErrorCode.DISCONNECTED, "the requesting daemon was replaced")
        }
        runtime.logs.stop()
        ActivationAttempts.mark(context)
        return executeTeardown(runtime.daemonClient, daemon, plan)
    }

    fun dismissTeardownFailures() = mutableState.update { it.copy(teardownFailures = null) }

    private var legacyRemovalPending = false

    private fun runAction(systemBusy: Set<String> = emptySet(), action: suspend () -> Unit) {
        if (runtime.consoleOperationBusy) return
        mutableState.update { it.copy(busy = true, systemBusy = systemBusy) }
        scope.launch {
            try {
                action()
            } finally {
                mutableState.update { it.copy(busy = legacyRemovalPending, systemBusy = emptySet()) }
            }
        }
    }

    private fun publishList(update: AppListUpdateState) = mutableState.update { it.copy(appListUpdate = update) }

    private fun publishBlocklistError(error: String?) = mutableState.update { it.copy(blocklistError = error) }

    private fun failAppList(failure: Exception) = publishList(
        AppListUpdateState.Failed(context.getString(R.string.apps_update_list_failed, failure.describe())),
    )

    private fun catalogueChanged() = mutableState.update { it.copy(catalogueRevision = it.catalogueRevision + 1) }

    private companion object {
        const val TAG = "PackageMaintenance"
    }
}
