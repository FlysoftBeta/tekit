package app.tekit

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageFileParams
import app.tekit.protocol.PackageParams
import app.tekit.protocol.PackageWriteParams
import app.tekit.protocol.PingReport
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface ActionState {
    data object Idle : ActionState
    data object Running : ActionState
    data class Succeeded(val text: String) : ActionState
    data class Failed(val error: RpcError) : ActionState
}

internal enum class Capability {
    PING, RESOLVE_UID, CMDSRV, CMDSRV_PRIV, FILE, ADB,
}

internal data class CapabilitiesState(
    val packageName: String = Endpoints.APP_PACKAGE,
    val customPath: String? = null,
    val writeContent: String = "",
    val readContent: String? = null,
    val actions: Map<Capability, ActionState> = emptyMap(),
) {
    val path: String
        get() = customPath ?: "/data/data/$packageName/files/capability.txt"

    operator fun get(capability: Capability): ActionState = actions[capability] ?: ActionState.Idle

    fun withAction(capability: Capability, action: ActionState): CapabilitiesState =
        copy(actions = actions + (capability to action))
}

internal class CapabilitiesViewModel(private val application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(CapabilitiesState())
    val state: StateFlow<CapabilitiesState> = mutableState.asStateFlow()

    fun setPackageName(value: String) {
        mutableState.update { it.copy(packageName = value) }
    }

    fun setPath(value: String) {
        mutableState.update { it.copy(customPath = value) }
    }

    fun setWriteContent(value: String) {
        mutableState.update { it.copy(writeContent = value) }
    }

    fun pingAll() = runAction(Capability.PING, Methods.EngPingAll, Unit) { reports ->
        val text = if (reports.isEmpty()) {
            application.getString(R.string.ping_empty)
        } else {
            reports.joinToString("\n\n", transform = ::formatPingReport)
        }
        ActionResult(text)
    }

    fun resolveUid() = runAction(Capability.RESOLVE_UID, Methods.EngResolveUid, packageParams()) {
        ActionResult(application.getString(R.string.result_uid, it.packageName, it.uid))
    }

    fun startCmdSrv() = runUnitAction(
        Capability.CMDSRV, Methods.EngStartCmdSrv, Unit, R.string.result_cmdsrv_started,
    )

    fun stopCmdSrv() = runUnitAction(
        Capability.CMDSRV, Methods.EngStopCmdSrv, Unit, R.string.result_cmdsrv_stopped,
    )

    fun openPriv() = runAction(Capability.CMDSRV_PRIV, Methods.EngOpenPriv, packageParams()) {
        ActionResult(application.getString(R.string.result_priv_opened, it.packageName, it.pid, it.uid))
    }

    fun privWhoami() = runAction(Capability.CMDSRV_PRIV, Methods.EngPrivWhoami, packageParams()) {
        ActionResult(application.getString(R.string.result_whoami, it.pid, it.uid, it.gid, it.context))
    }

    fun closePriv() = runUnitAction(
        Capability.CMDSRV_PRIV, Methods.EngClosePriv, packageParams(), R.string.result_priv_closed,
    )

    fun writeFile() {
        val input = state.value
        val params = PackageWriteParams(input.packageName, input.path, input.writeContent)
        runAction(Capability.FILE, Methods.EngWriteFile, params) {
            ActionResult(application.getString(R.string.result_file_written, it.bytes, it.path))
        }
    }

    fun readFile() {
        val input = state.value
        val params = PackageFileParams(input.packageName, input.path)
        runAction(Capability.FILE, Methods.EngReadFile, params) {
            ActionResult(application.getString(R.string.result_file_read, it.path), it.content)
        }
    }

    fun stopAdb() = runUnitAction(
        Capability.ADB, Methods.EngStopAdb, Unit, R.string.result_adb_stopped,
    )

    private fun packageParams(): PackageParams = PackageParams(state.value.packageName)

    private fun <P> runUnitAction(
        capability: Capability,
        method: Method<P, Unit>,
        params: P,
        @StringRes result: Int,
    ) = runAction(capability, method, params) { ActionResult(application.getString(result)) }

    private fun <P, R> runAction(
        capability: Capability,
        method: Method<P, R>,
        params: P,
        present: (R) -> ActionResult,
    ) {
        if (state.value[capability] == ActionState.Running) return
        mutableState.update {
            val running = it.withAction(capability, ActionState.Running)
            if (capability == Capability.FILE) running.copy(readContent = null) else running
        }
        viewModelScope.launch {
            try {
                val result = present(EngConnection.call(method, params))
                mutableState.update {
                    it.withAction(capability, ActionState.Succeeded(result.text))
                        .copy(readContent = result.readContent ?: it.readContent)
                }
            } catch (e: RpcException) {
                mutableState.update { it.withAction(capability, ActionState.Failed(e.toError())) }
            }
        }
    }

    private fun formatPingReport(report: PingReport): String {
        val identity = report.result
        val rttMs = report.rttMs
        if (report.error == null && identity != null && rttMs != null) {
            return application.getString(
                R.string.ping_success,
                report.nodeId,
                rttMs,
                application.getString(identity.role.labelRes()),
                identity.pid,
                identity.uid,
                identity.context,
            )
        }
        val error = report.error
            ?: RpcError(ErrorCode.PROTOCOL, application.getString(R.string.ping_incomplete))
        val execution = application.getString(error.code.executionLabelRes())
        val text = application.getString(R.string.action_error, error.code.name, execution, error.message)
        return application.getString(R.string.ping_error, report.nodeId, text)
    }

    private data class ActionResult(val text: String, val readContent: String? = null)
}

@StringRes
internal fun ErrorCode.executionLabelRes(): Int =
    if (mayHaveExecuted) R.string.action_may_have_executed else R.string.action_not_executed
