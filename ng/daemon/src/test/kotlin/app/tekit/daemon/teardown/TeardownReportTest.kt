package app.tekit.daemon.teardown

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeardownReportTest {
    @Test
    fun aRunWithoutFailuresSucceeded() {
        val report = TeardownReport()

        assertTrue(report.succeeded)
        assertEquals(emptyList<TeardownStep>(), report.failures.map { it.step })
    }

    @Test
    fun everyFailureIsKeptInExecutionOrder() {
        val report = TeardownReport()

        report.record(TeardownStep.UNINSTALL_APPS, RpcError(ErrorCode.INTERNAL, "first"))
        report.record(TeardownStep.SYSTEM, RpcError(ErrorCode.NOT_FOUND, "second"))
        report.record(TeardownStep.UNINSTALL_APPS, RpcError(ErrorCode.TIMEOUT, "third"))

        assertFalse(report.succeeded)
        assertEquals(
            listOf(
                TeardownStep.UNINSTALL_APPS,
                TeardownStep.SYSTEM,
                TeardownStep.UNINSTALL_APPS,
            ),
            report.failures.map { it.step },
        )
        assertEquals(
            listOf(ErrorCode.INTERNAL, ErrorCode.NOT_FOUND, ErrorCode.TIMEOUT),
            report.failures.map { it.error.code },
        )
        assertEquals("first", report.failures[0].error.message)
    }

    @Test
    fun anRpcFailureKeepsItsCodeAndNamesTheOperation() {
        val report = TeardownReport()

        report.record(
            TeardownStep.SYSTEM,
            "clear the always-on VPN",
            RpcException(ErrorCode.PERMISSION_DENIED, "the settings provider refused"),
        )

        val failure = report.failures.single()
        assertEquals(TeardownStep.SYSTEM, failure.step)
        assertEquals(ErrorCode.PERMISSION_DENIED, failure.error.code)
        assertEquals(
            "clear the always-on VPN: the settings provider refused",
            failure.error.message,
        )
    }

    @Test
    fun anUnexpectedFailureBecomesInternalAndKeepsItsDescription() {
        val report = TeardownReport()

        report.record(
            TeardownStep.MDM_ROWS,
            "delete the MDM row of com.example",
            IllegalStateException("the cursor is closed"),
        )

        val failure = report.failures.single()
        assertEquals(ErrorCode.INTERNAL, failure.error.code)
        assertTrue(failure.error.message.contains("delete the MDM row of com.example"))
        assertTrue(failure.error.message.contains("the cursor is closed"))
    }
}
