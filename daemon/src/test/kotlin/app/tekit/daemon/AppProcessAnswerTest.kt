package app.tekit.daemon

import app.tekit.daemon.system.uniqueProcessInUser
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AppProcessAnswerTest {
    @Test
    fun `a process started from the installed APK is current`() {
        assertEquals(AppProcessAnswer.CURRENT, appProcessAnswer(INSTALLED, INSTALLED))
    }

    @Test
    fun `a process started from another APK is replaced even at the same version`() {
        assertEquals(AppProcessAnswer.REPLACED, appProcessAnswer(REPLACED, INSTALLED))
    }

    @Test
    fun `only a refusal from the running App counts as replaced`() {
        assertEquals(
            AppProcessAnswer.REPLACED,
            appProcessFailure(failure(IllegalStateException("the App APK is missing"))),
        )
        assertEquals(AppProcessAnswer.NONE, appProcessFailure(failure(SecurityException("denied"))))
        assertEquals(AppProcessAnswer.NONE, appProcessFailure(failure(null)))
    }

    @Test
    fun `a same-name Companion cannot be selected for Primary process recovery`() {
        val companionUid = 10_000
        val primaryUser = 10
        val primaryUid = primaryUser * Endpoints.USER_ID_RANGE + companionUid

        assertEquals(primaryUid, uniqueProcessInUser(listOf(companionUid, primaryUid), primaryUser) { it })
        assertNull(uniqueProcessInUser(listOf(companionUid), primaryUser) { it })
    }

    @Test
    fun `ambiguous process recovery targets in the same user fail closed`() {
        val primaryUser = 10
        val firstUid = primaryUser * Endpoints.USER_ID_RANGE + 10_000
        val secondUid = firstUid + 1

        val failure = assertThrows(RpcException::class.java) {
            uniqueProcessInUser(listOf(firstUid, secondUid), primaryUser) { it }
        }
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
    }

    private fun failure(cause: Throwable?) =
        RpcException(ErrorCode.INTERNAL, "could not call attach", cause)

    private companion object {
        const val INSTALLED = "/data/app/app.tekit-2/base.apk"
        const val REPLACED = "/data/app/app.tekit-1/base.apk"
    }
}
