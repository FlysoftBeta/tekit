package app.tekit.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.tekit.R
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteResult

/** One destructive maintenance action; each one is confirmed on its own. */
internal enum class RemovalAction(
    val title: String,
    val summary: String,
    val warning: String,
    val confirmLabel: String,
) {
    REMOVE_COMPANION(
        title = "移除主侧 Companion",
        summary = "清除主用户侧 Companion、主用户设置与 MDM 应用行白名单；managed profile 保留",
        warning = "将清除主用户侧的 Companion、主用户设置与 MDM 应用行白名单。\n\n" +
            "不会删除当前 managed profile，也不会因此卸载托管应用。",
        confirmLabel = "移除主侧 Companion",
    ),
    DELETE_MANAGED_PROFILE(
        title = "删除 managed profile",
        summary = "删除当前 managed profile（含 managed Primary、设置与当前 App）；主用户侧保留",
        warning = "将删除当前 managed profile，包括 managed Primary、设置、数据与当前 App。\n\n" +
            "主用户侧保留；此操作不可撤销。",
        confirmLabel = "删除 managed profile",
    ),
    ;

    /** Both actions need a live daemon and the page's single-operation lock. */
    fun available(daemonConnected: Boolean, busy: Boolean): Boolean = daemonConnected && !busy
}

/** The failed result of one removal action, shown until dismissed. */
internal sealed interface RemovalFailure {
    val title: String
    val details: String
    val unconfirmed: Boolean

    data class CompanionRemove(val result: CompanionRemoveResult) : RemovalFailure {
        override val unconfirmed = result.failures.any { it.error.code == ErrorCode.TIMEOUT }
        override val title = if (unconfirmed) "主侧 Companion 移除结果未确认" else "移除主侧 Companion 未完成"
        override val details: String = companionRemoveFailuresText(result)
    }

    data class ManagedProfileDelete(val result: ManagedProfileDeleteResult) : RemovalFailure {
        override val unconfirmed = result.failures.any { it.error.code == ErrorCode.TIMEOUT }
        override val title =
            if (unconfirmed) "managed profile 删除结果未确认" else "删除 managed profile 操作未完成"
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
