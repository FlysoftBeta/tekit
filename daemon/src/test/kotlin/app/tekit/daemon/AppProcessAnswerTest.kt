package app.tekit.daemon

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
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
    fun `a build that does not report its APK is replaced`() {
        assertEquals(AppProcessAnswer.REPLACED, appProcessAnswer(null, INSTALLED))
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

    private fun failure(cause: Throwable?) =
        RpcException(ErrorCode.INTERNAL, "could not call attach", cause)

    private companion object {
        const val INSTALLED = "/data/app/app.tekit-2/base.apk"
        const val REPLACED = "/data/app/app.tekit-1/base.apk"
    }
}
