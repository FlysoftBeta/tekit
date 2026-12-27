package app.tekit.ui

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.catalog.SystemApp
import app.tekit.logs.LogEvent
import app.tekit.logs.LogPreset
import app.tekit.logs.LogReason
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import app.tekit.state.LogCollectConfig
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnState
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The catalogue name of [app], or its package name when the row has none. */
internal fun SystemApp.displayName(): String = row.name.ifBlank { row.packageName }

internal fun vpnStateLabel(context: Context, state: VpnState): String =
    when (state) {
        VpnState.Stopped -> context.getString(R.string.vpn_state_stopped)
        VpnState.Starting -> context.getString(R.string.vpn_state_starting)
        is VpnState.Running -> context.getString(R.string.vpn_state_running)
        is VpnState.Failed -> context.getString(R.string.vpn_state_failed, state.message)
    }

internal fun kernelReloadLabel(context: Context, state: KernelReloadState): String =
    when (state) {
        KernelReloadState.Idle -> context.getString(R.string.kernel_state_idle)
        KernelReloadState.Running -> context.getString(R.string.kernel_state_running)
        KernelReloadState.Succeeded -> context.getString(R.string.kernel_state_succeeded)
        is KernelReloadState.Failed -> context.getString(R.string.kernel_state_failed, state.message)
    }

internal fun updatePhaseLabel(context: Context, phase: UpdatePhase): String =
    context.getString(
        when (phase) {
            UpdatePhase.IDLE -> R.string.update_phase_idle
            UpdatePhase.INSTALLING -> R.string.update_phase_installing
            UpdatePhase.INSTALLED -> R.string.update_phase_installed
            UpdatePhase.COMPLETE -> R.string.update_phase_complete
            UpdatePhase.FAILED -> R.string.update_phase_failed
        },
    )

/** The persisted update phase plus the message of the current or last run. */
internal fun updateSummary(context: Context, snapshot: ProductRuntime.Snapshot): String {
    val update = snapshot.state.update
    val phase = context.getString(
        when (update.phase) {
            UpdatePhase.IDLE -> R.string.update_idle
            UpdatePhase.INSTALLING -> R.string.update_installing
            UpdatePhase.INSTALLED -> R.string.update_installed
            UpdatePhase.COMPLETE -> R.string.update_complete
            UpdatePhase.FAILED -> R.string.update_failed
        },
        update.targetVersionCode,
    )
    val note = snapshot.lastUpdateMessage?.takeIf { it.isNotBlank() }
        ?: update.detail?.takeIf { it.isNotBlank() }
    return if (note == null) {
        context.getString(R.string.update_summary, phase)
    } else {
        context.getString(R.string.update_summary_note, phase, note)
    }
}

internal fun updateOperationMessage(context: Context, result: Result<UpdateStatus>): String =
    result.fold(
        onSuccess = { updateResultLabel(context, it) },
        onFailure = { failure ->
            val message = if (failure is RpcException &&
                (failure.code.mayHaveExecuted || failure.code == ErrorCode.PROTOCOL)
            ) {
                R.string.msg_update_unknown_reason
            } else {
                R.string.msg_update_failed_reason
            }
            context.getString(message, failure.describe())
        },
    )

private fun updateResultLabel(context: Context, status: UpdateStatus): String {
    val phase = updatePhaseLabel(context, status.phase)
    val detail = status.detail?.takeIf { it.isNotBlank() }
    return if (detail == null) {
        context.getString(R.string.update_result, phase, status.targetVersionCode)
    } else {
        context.getString(R.string.update_result_detail, phase, status.targetVersionCode, detail)
    }
}

internal fun teardownStepLabel(context: Context, step: TeardownStep): String =
    context.getString(
        when (step) {
            TeardownStep.UNINSTALL_APPS -> R.string.teardown_step_uninstall_apps
            TeardownStep.MDM_ROWS -> R.string.teardown_step_mdm_rows
            TeardownStep.MDM_POLICY -> R.string.teardown_step_mdm_policy
            TeardownStep.SYSTEM -> R.string.teardown_step_system
            TeardownStep.UNINSTALL_SELF -> R.string.teardown_step_uninstall_self
        },
    )

internal fun teardownFailuresText(context: Context, result: TeardownResult): String =
    result.failures.joinToString("\n") { failure ->
        context.getString(
            R.string.teardown_failure,
            teardownStepLabel(context, failure.step),
            failure.error.code.name,
            failure.error.message,
        )
    }

/** The installed App version shown on the status screen. */
internal fun appVersion(context: Context): String {
    val info = installedPackageInfo(context.packageManager, context.packageName)
        ?: return "?"
    return context.getString(
        R.string.app_version,
        info.versionName ?: "?",
        info.longVersionCode,
    )
}

/** What the App can show about one managed package; [installed] is false when it is gone. */
internal data class InstalledAppFacts(
    val label: String,
    val packageName: String,
    val version: String?,
    val installed: Boolean,
    val icon: ImageBitmap?,
)

internal fun installedAppFacts(context: Context, packageName: String): InstalledAppFacts {
    val packageManager = context.packageManager
    val info = installedPackageInfo(packageManager, packageName)
        ?: return InstalledAppFacts(packageName, packageName, null, false, null)
    val label = info.applicationInfo
        ?.let { packageManager.getApplicationLabel(it).toString() }
        ?: packageName
    val version = info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString()
    val icon = try {
        info.applicationInfo?.let { packageManager.getApplicationIcon(it).toImageBitmap() }
    } catch (failure: RuntimeException) {
        null
    }
    return InstalledAppFacts(label, packageName, version, true, icon)
}

/**
 * Loads the facts of [packageNames] off the main thread and refreshes the cached map when the list
 * or [refreshKey] changes, so list recomposition never performs PackageManager lookups.
 */
@Composable
internal fun rememberInstalledAppFacts(
    packageNames: List<String>,
    refreshKey: Any? = null,
): Map<String, InstalledAppFacts> {
    val context = LocalContext.current
    var facts by remember { mutableStateOf<Map<String, InstalledAppFacts>>(emptyMap()) }
    LaunchedEffect(packageNames, refreshKey) {
        facts = withContext(Dispatchers.IO) {
            packageNames.associateWith { installedAppFacts(context, it) }
        }
    }
    return facts
}

@Suppress("DEPRECATION")
private fun installedPackageInfo(packageManager: PackageManager, packageName: String): PackageInfo? =
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            packageManager.getPackageInfo(packageName, 0)
        }
    } catch (failure: PackageManager.NameNotFoundException) {
        null
    }

/** Whether the collector runs, as the log rows show it. */
internal fun logStateLabel(context: Context, config: LogCollectConfig, collecting: Boolean): String =
    context.getString(
        when {
            !config.enabled -> R.string.log_state_disabled
            collecting -> R.string.log_state_collecting
            else -> R.string.log_state_waiting
        },
    )

internal fun logReasonLabel(context: Context, event: LogEvent): String =
    when (event.reason) {
        LogReason.BOOT -> context.getString(R.string.log_reason_boot)
        LogReason.MANUAL -> context.getString(R.string.log_reason_manual)
        LogReason.KEYWORD -> context.getString(R.string.log_reason_keyword, event.trigger.orEmpty())
        LogReason.PRESET -> {
            val name = event.trigger.orEmpty()
            logPresetLabelOrNull(context, name) ?: name
        }
    }

internal fun logPresetLabel(context: Context, preset: LogPreset): String =
    context.getString(
        when (preset) {
            LogPreset.FORCE_STOP -> R.string.log_preset_force_stop
            LogPreset.CRASH -> R.string.log_preset_crash
            LogPreset.APP_START -> R.string.log_preset_app_start
            LogPreset.PACKAGE_CHANGE -> R.string.log_preset_package_change
        },
    )

private fun logPresetLabelOrNull(context: Context, name: String): String? =
    LogPreset.fromName(name)?.let { logPresetLabel(context, it) }

internal fun logTimeLabel(epochMs: Long): String =
    DateFormat.getDateTimeInstance().format(Date(epochMs))
