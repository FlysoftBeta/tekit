package app.tekit.daemon.companion

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionRemoveReportTest {
    @Test
    fun aRunWithoutFailuresSucceeded() {
        val report = CompanionRemoveReport()

        assertTrue(report.succeeded)
        assertTrue(report.result().failures.isEmpty())
    }

    @Test
    fun everyFailureIsKeptInExecutionOrderWithOnlyItsError() {
        val report = CompanionRemoveReport()

        report.record(RpcError(ErrorCode.INTERNAL, "first"))
        report.record(
            "remove tekit's MDM policy",
            RpcException(ErrorCode.TIMEOUT, "second"),
        )

        assertFalse(report.succeeded)
        val failures = report.result().failures
        assertEquals(2, failures.size)
        assertEquals(ErrorCode.INTERNAL, failures[0].error.code)
        assertEquals("first", failures[0].error.message)
        assertEquals(ErrorCode.TIMEOUT, failures[1].error.code)
        assertEquals("remove tekit's MDM policy: second", failures[1].error.message)
    }

    @Test
    fun anRpcFailureKeepsItsCodeAndNamesTheOperation() {
        val error = companionRemoveError(
            "clear the main-user always-on VPN",
            RpcException(ErrorCode.PERMISSION_DENIED, "the settings provider refused"),
        )

        assertEquals(ErrorCode.PERMISSION_DENIED, error.code)
        assertEquals(
            "clear the main-user always-on VPN: the settings provider refused",
            error.message,
        )
    }

    @Test
    fun anUnexpectedFailureBecomesInternalAndKeepsItsDescription() {
        val error = companionRemoveError(
            "delete the MDM row of com.example",
            IllegalStateException("the cursor is closed"),
        )

        assertEquals(ErrorCode.INTERNAL, error.code)
        assertTrue(error.message.contains("delete the MDM row of com.example"))
        assertTrue(error.message.contains("the cursor is closed"))
    }
}
