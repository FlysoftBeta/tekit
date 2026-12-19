package app.tekit.ui

import app.tekit.protocol.CompanionRemoveFailure
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteFailure
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.RpcError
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

        assertTrue(warning.contains("不会删除当前 managed profile"))
        assertTrue(warning.contains("不会因此卸载托管应用"))
    }

    @Test
    fun managedProfileDeletionWarningNamesTheProfileAndCurrentApp() {
        val warning = RemovalAction.DELETE_MANAGED_PROFILE.warning

        assertTrue(warning.contains("删除当前 managed profile"))
        assertTrue(warning.contains("当前 App"))
        assertTrue(warning.contains("主用户侧保留"))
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
            CompanionRemoveResult(
                listOf(
                    CompanionRemoveFailure(RpcError(ErrorCode.INTERNAL, "boom")),
                    CompanionRemoveFailure(RpcError(ErrorCode.UNAVAILABLE, "gone")),
                ),
            ),
        )

        assertEquals("移除主侧 Companion 未完成", failure.title)
        assertEquals("INTERNAL：boom\nUNAVAILABLE：gone", failure.details)
        assertTrue(failure.dialogText().contains("以下项目失败"))
    }

    @Test
    fun managedProfileDeleteFailuresListEveryErrorCodeAndMessage() {
        val failure = RemovalFailure.ManagedProfileDelete(
            ManagedProfileDeleteResult(
                listOf(ManagedProfileDeleteFailure(RpcError(ErrorCode.IO_ERROR, "unwritable"))),
            ),
        )

        assertEquals("删除 managed profile 操作未完成", failure.title)
        assertEquals("IO_ERROR：unwritable", failure.details)
    }

    @Test
    fun unconfirmedRemovalResultsAskTheUserToCheckAndroidBeforeRetrying() {
        val timeout = RpcError(ErrorCode.TIMEOUT, "result unknown")
        val companion = RemovalFailure.CompanionRemove(
            CompanionRemoveResult(listOf(CompanionRemoveFailure(timeout))),
        )
        val profile = RemovalFailure.ManagedProfileDelete(
            ManagedProfileDeleteResult(listOf(ManagedProfileDeleteFailure(timeout))),
        )

        assertEquals("主侧 Companion 移除结果未确认", companion.title)
        assertEquals("managed profile 删除结果未确认", profile.title)
        for (failure in listOf(companion, profile)) {
            assertTrue(failure.dialogText().contains("先在 Android 设置中检查实际状态"))
        }
    }
}
