package app.tekit.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.tekit.R
import app.tekit.primary.CompanionRemovalRecordWriteException
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** One destructive maintenance action; each one is confirmed on its own. */
internal enum class RemovalAction(
    val title: String,
    val summary: String,
    val warning: String,
    val confirmLabel: String,
    val successMessage: String,
    private val failedMessage: String,
    private val unconfirmedMessage: String,
) {
    REMOVE_COMPANION(
        title = "移除域外 Companion",
        summary = "移除域外 Companion，清理相关设置、MDM 目录登记和安装白名单",
        warning = "将移除域外 Companion，并清理相关的主用户设置、MDM 目录登记和安装白名单。\n\n" +
            "当前工作资料及其中的应用会保留。",
        confirmLabel = "移除域外 Companion",
        successMessage = "域外 Companion 已移除",
        failedMessage = "移除域外 Companion 失败",
        unconfirmedMessage = "无法确认域外 Companion 的移除结果。请在 Android 设置中检查主用户的应用状态，再按需重试。",
    ),
    DELETE_MANAGED_PROFILE(
        title = "删除工作资料",
        summary = "删除当前工作资料及其中的应用、设置和数据",
        warning = "将删除当前工作资料及其中的应用（包括此 App）、设置和数据。\n\n" +
            "域外 Companion 会保留。此操作不可撤销。",
        confirmLabel = "删除工作资料",
        successMessage = "工作资料已删除",
        failedMessage = "删除工作资料失败",
        unconfirmedMessage = "无法确认工作资料的删除结果。请在 Android 设置中检查工作资料状态，再按需重试。",
    ),
    ;

    /** Both actions require a ready Daemon and idle maintenance controls. */
    fun available(daemonConnected: Boolean, busy: Boolean): Boolean = daemonConnected && !busy

    fun failureMessage(failure: Exception): String {
        if (this == REMOVE_COMPANION && failure is CompanionRemovalRecordWriteException) {
            return "$successMessage，但无法更新本地保存的状态。界面显示的安装状态可能已过时。"
        }
        val code = (failure as? RpcException)?.code
        val message = if (code?.mayHaveExecuted == true || code == ErrorCode.PROTOCOL) {
            unconfirmedMessage
        } else {
            failedMessage
        }
        return "$message\n${failure.describe()}"
    }
}

/** The failed result of one removal action, shown until dismissed. */
internal sealed interface RemovalFailure {
    val title: String
    val details: String
    val unconfirmed: Boolean

    data class CompanionRemove(val result: CompanionRemoveResult) : RemovalFailure {
        override val unconfirmed = result.failures.any { it.error.code == ErrorCode.TIMEOUT }
        override val title = if (unconfirmed) "域外 Companion 移除结果未确认" else "移除域外 Companion 未完成"
        override val details: String = companionRemoveFailuresText(result)
    }

    data class ManagedProfileDelete(val result: ManagedProfileDeleteResult) : RemovalFailure {
        override val unconfirmed = result.failures.any { it.error.code == ErrorCode.TIMEOUT }
        override val title =
            if (unconfirmed) "工作资料删除结果未确认" else "删除工作资料未完成"
        override val details: String = managedProfileDeleteFailuresText(result)
    }
}

internal fun RemovalFailure.dialogText(): String =
    if (unconfirmed) {
        "请先在 Android 设置中检查实际状态，再按需重试。\n$details"
    } else {
        "以下项目失败，可以重试：\n$details"
    }

/**
 * Confirms one removal action with its own warning. The dialog is shown for one action at a time;
 * the caller starts that action and closes the dialog.
 */
@Composable
internal fun RemovalDialog(
    action: RemovalAction,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(action.title) },
        text = {
            Text(
                text = action.warning,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm()
                    onDismiss()
                },
                enabled = !busy,
            ) {
                Text(
                    text = action.confirmLabel,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
