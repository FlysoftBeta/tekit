package app.tekit.ui

import app.tekit.primary.CompanionRemovalCompletion
import app.tekit.primary.ManagedProfileDeletionCompletion
import app.tekit.protocol.CompanionRemoveFailure
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteFailure
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemovalActionTest {
    @Test
    fun theTwoActionsHaveDistinctTitlesSummariesAndConfirmations() {
        val main = RemovalAction.REMOVE_COMPANION
        val managed = RemovalAction.DELETE_MANAGED_PROFILE

        assertNotEquals(main.title, managed.title)
        assertNotEquals(main.summary, managed.summary)
        assertNotEquals(main.warning, managed.warning)
        assertNotEquals(main.confirmLabel, managed.confirmLabel)
    }

    @Test
    fun companionRemovalWarningKeepsTheManagedProfile() {
        val warning = RemovalAction.REMOVE_COMPANION.warning

        assertTrue(warning.contains("移除域外 Companion"))
        assertTrue(warning.contains("当前工作资料及其中的应用会保留"))
    }

    @Test
    fun managedProfileDeletionWarningNamesTheProfileAndCurrentApp() {
        val warning = RemovalAction.DELETE_MANAGED_PROFILE.warning

        assertTrue(warning.contains("删除当前工作资料"))
        assertTrue(warning.contains("包括此 App"))
        assertTrue(warning.contains("域外 Companion 会保留"))
        assertTrue(warning.contains("此操作不可撤销"))
    }

    @Test
    fun actionsNeedADaemonAndTheOperationLock() {
        for (action in RemovalAction.entries) {
            assertTrue(action.available(daemonConnected = true, busy = false))
            assertFalse(action.available(daemonConnected = false, busy = false))
            assertFalse(action.available(daemonConnected = true, busy = true))
        }
    }

    @Test
    fun companionRemoveFailuresListEveryErrorCodeAndMessage() {
        val failure = RemovalFailure.CompanionRemove(
            CompanionRemovalCompletion.Incomplete(
                CompanionRemoveResult(
                    listOf(
                        CompanionRemoveFailure(RpcError(ErrorCode.INTERNAL, "boom")),
                        CompanionRemoveFailure(RpcError(ErrorCode.UNAVAILABLE, "gone")),
                    ),
                ),
            ),
        )

        assertEquals("移除域外 Companion 未完成", failure.title)
        assertEquals("INTERNAL：boom\nUNAVAILABLE：gone", failure.details)
        assertTrue(failure.dialogText().contains("以下项目失败"))
    }

    @Test
    fun managedProfileDeleteFailuresListEveryErrorCodeAndMessage() {
        val failure = RemovalFailure.ManagedProfileDelete(
            ManagedProfileDeletionCompletion.Incomplete(
                ManagedProfileDeleteResult(
                    listOf(ManagedProfileDeleteFailure(RpcError(ErrorCode.IO_ERROR, "unwritable"))),
                ),
            ),
        )

        assertEquals("删除工作资料未完成", failure.title)
        assertEquals("IO_ERROR：unwritable", failure.details)
    }

    @Test
    fun unconfirmedRemovalResultsAskTheUserToCheckAndroidBeforeRetrying() {
        val timeout = RpcError(ErrorCode.TIMEOUT, "result unknown")
        val companion = RemovalFailure.CompanionRemove(
            CompanionRemovalCompletion.Incomplete(CompanionRemoveResult(listOf(CompanionRemoveFailure(timeout)))),
        )
        val profile = RemovalFailure.ManagedProfileDelete(
            ManagedProfileDeletionCompletion.Incomplete(
                ManagedProfileDeleteResult(listOf(ManagedProfileDeleteFailure(timeout))),
            ),
        )

        assertEquals("域外 Companion 移除结果未确认", companion.title)
        assertEquals("工作资料删除结果未确认", profile.title)
        for (failure in listOf(companion, profile)) {
            assertTrue(failure.dialogText().contains("先在 Android 设置中检查实际状态"))
        }
    }

    @Test
    fun uncertainRpcFailuresAskTheUserToCheckTheRequestedTarget() {
        for (code in listOf(ErrorCode.TIMEOUT, ErrorCode.DISCONNECTED, ErrorCode.PROTOCOL, ErrorCode.IO_ERROR)) {
            val failure = RpcException(code, "no usable reply")
            val companion = RemovalAction.REMOVE_COMPANION.failureMessage(
                failure.describe(),
                CompanionRemovalCompletion.Failed(failure).unconfirmed,
            )
            val profile = RemovalAction.DELETE_MANAGED_PROFILE.failureMessage(
                failure.describe(),
                ManagedProfileDeletionCompletion.Failed(failure).unconfirmed,
            )

            assertTrue(companion.contains("在 Android 设置中检查主用户的应用状态，再按需重试"))
            assertTrue(profile.contains("在 Android 设置中检查工作资料状态，再按需重试"))
            assertTrue(companion.endsWith("no usable reply"))
            assertTrue(profile.endsWith("no usable reply"))
        }
    }

    @Test
    fun confirmedCompanionRemovalWithAnUnsavedRecordWarnsOfStaleInstallStatus() {
        assertEquals(
            "域外 Companion 已移除，但无法更新本地保存的状态。界面显示的安装状态可能已过时。",
            companionRemovalRecordUnsavedMessage,
        )
    }

    @Test
    fun failedCompanionRemovalIntentSaveReportsFailure() {
        val failure = IllegalStateException("cannot write app state")

        assertEquals(
            "移除域外 Companion 失败\nIllegalStateException: cannot write app state",
            RemovalAction.REMOVE_COMPANION.failureMessage(
                failure.describe(),
                CompanionRemovalCompletion.Failed(failure).unconfirmed,
            ),
        )
    }

    @Test
    fun rejectedRpcFailuresReportTheRequestedOperationAndError() {
        val failure = RpcException(ErrorCode.UNAVAILABLE, "no Primary session")

        assertEquals(
            "移除域外 Companion 失败\nno Primary session",
            RemovalAction.REMOVE_COMPANION.failureMessage(
                failure.describe(),
                CompanionRemovalCompletion.Failed(failure).unconfirmed,
            ),
        )
        assertEquals(
            "删除工作资料失败\nno Primary session",
            RemovalAction.DELETE_MANAGED_PROFILE.failureMessage(
                failure.describe(),
                ManagedProfileDeletionCompletion.Failed(failure).unconfirmed,
            ),
        )
    }
}
