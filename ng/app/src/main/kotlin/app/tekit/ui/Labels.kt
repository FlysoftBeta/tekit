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
import androidx.compose.ui.platform.LocalContext
import app.tekit.ProductRuntime
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun vpnStateLabel(state: VpnState): String =
    when (state) {
        VpnState.Stopped -> "已停止"
        VpnState.Starting -> "启动中"
        is VpnState.Running -> "运行中（${state.controller}）"
        is VpnState.Failed -> "失败：${state.message}"
    }

internal fun kernelReloadLabel(state: KernelReloadState): String =
    when (state) {
        KernelReloadState.Idle -> "空闲"
        KernelReloadState.Running -> "重载中"
        KernelReloadState.Succeeded -> "已重载"
        is KernelReloadState.Failed -> "失败：${state.message}"
    }

internal fun updatePhaseLabel(phase: UpdatePhase): String =
    when (phase) {
        UpdatePhase.IDLE -> "空闲"
        UpdatePhase.INSTALLING -> "正在安装"
        UpdatePhase.INSTALLED -> "已安装更新，等待 daemon 重启"
        UpdatePhase.COMPLETE -> "更新已完成"
        UpdatePhase.FAILED -> "更新失败"
    }

/** The persisted update phase plus the message of the current or last run. */
internal fun updateSummary(snapshot: ProductRuntime.Snapshot): String {
    val update = snapshot.state.update
    val phase =
        when (update.phase) {
            UpdatePhase.IDLE -> "空闲"
            UpdatePhase.INSTALLING -> "正在安装（目标版本 ${update.targetVersionCode}）"
            UpdatePhase.INSTALLED -> "已安装（目标版本 ${update.targetVersionCode}），等待 daemon 重启"
            UpdatePhase.COMPLETE -> "已完成（版本 ${update.targetVersionCode}）"
            UpdatePhase.FAILED -> "失败（目标版本 ${update.targetVersionCode}）"
        }
    val note =
        snapshot.lastUpdateMessage?.takeIf { it.isNotBlank() }
            ?: update.detail?.takeIf { it.isNotBlank() }
    return buildString {
        append("更新：").append(phase)
        note?.let { append('\n').append(it) }
    }
}

internal fun updateResultLabel(status: UpdateStatus): String {
    val phase = updatePhaseLabel(status.phase)
    val detail = status.detail?.takeIf { it.isNotBlank() }
    return if (detail == null) {
        "更新：$phase（目标版本 ${status.targetVersionCode}）"
    } else {
        "更新：$phase（目标版本 ${status.targetVersionCode}）：$detail"
    }
}

internal fun teardownStepLabel(step: TeardownStep): String =
    when (step) {
        TeardownStep.UNINSTALL_APPS -> "卸载托管应用"
        TeardownStep.MDM_ROWS -> "删除 MDM 应用行"
        TeardownStep.MDM_POLICY -> "移除 MDM 策略与安装白名单"
        TeardownStep.SYSTEM -> "恢复系统设置与权限"
        TeardownStep.UNINSTALL_SELF -> "卸载 tekit 自身"
    }

internal fun teardownFailuresText(result: TeardownResult): String =
    result.failures.joinToString("\n") { failure ->
        "${teardownStepLabel(failure.step)}：${failure.error.code.name} ${failure.error.message}"
    }

/** The installed App version shown on the status screen. */
internal fun appVersion(context: Context): String {
    val info = installedPackageInfo(context.packageManager, context.packageName)
        ?: return "?"
    return "${info.versionName ?: "?"} (${info.longVersionCode})"
}

/** What the App can show about one managed package; [installed] is false when it is gone. */
internal data class InstalledAppFacts(
    val label: String,
    val packageName: String,
    val version: String?,
    val installed: Boolean,
)

internal fun installedAppFacts(context: Context, packageName: String): InstalledAppFacts {
    val packageManager = context.packageManager
    val info = installedPackageInfo(packageManager, packageName)
        ?: return InstalledAppFacts(packageName, packageName, null, false)
    val label = info.applicationInfo
        ?.let { packageManager.getApplicationLabel(it).toString() }
        ?: packageName
    val version = info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString()
    return InstalledAppFacts(label, packageName, version, true)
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
