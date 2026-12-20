package app.tekit.ui

import app.tekit.R
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemAppOperationTest {
    @Test
    fun `possibly executed operations report unconfirmed results`() {
        for (code in listOf(ErrorCode.DISCONNECTED, ErrorCode.TIMEOUT, ErrorCode.IO_ERROR, ErrorCode.INTERNAL)) {
            val error = RpcException(code, "unknown result")
            assertEquals(R.string.msg_system_app_install_unconfirmed, SystemAppOperation.INSTALL.failureMessage(error))
            assertEquals(R.string.msg_system_app_update_unconfirmed, SystemAppOperation.UPDATE.failureMessage(error))
            assertEquals(R.string.msg_system_app_uninstall_unconfirmed, SystemAppOperation.UNINSTALL.failureMessage(error))
        }
    }

    @Test
    fun `unexecuted operations and local download errors keep failure messages`() {
        val unavailable = RpcException(ErrorCode.UNAVAILABLE, "session unavailable")
        assertEquals(R.string.msg_system_app_uninstall_failed, SystemAppOperation.UNINSTALL.failureMessage(unavailable))
        val downloadFailed = IOException("download failed")
        assertEquals(R.string.msg_system_app_update_failed, SystemAppOperation.UPDATE.failureMessage(downloadFailed))
        val invalid = RpcException(ErrorCode.PROTOCOL, "invalid APK")
        assertEquals(R.string.msg_system_app_install_failed, SystemAppOperation.INSTALL.failureMessage(invalid))
    }

    @Test
    fun `a rejected install stream is a failure even when the underlying RPC outcome is uncertain`() {
        val rpcFailure = RpcException(ErrorCode.DISCONNECTED, "session lost")
        val sourceFailure = IOException("install stream failed")
        val rejected = DaemonStreamWriteException(sourceFailure, inputRejected = true, callFailure = rpcFailure)
        val unconfirmed = DaemonStreamWriteException(sourceFailure, inputRejected = false, callFailure = rpcFailure)
        assertEquals(R.string.msg_system_app_install_failed, SystemAppOperation.INSTALL.failureMessage(rejected))
        assertEquals(R.string.msg_system_app_install_unconfirmed, SystemAppOperation.INSTALL.failureMessage(unconfirmed))
    }
}
