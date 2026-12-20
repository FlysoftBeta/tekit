package app.tekit.ipc

import app.tekit.RuntimeRole
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonAttachAccessTest {
    @Test
    fun `attach requires the Binder system UID`() {
        assertThrows(SecurityException::class.java) {
            DaemonAttachAccess.requireSystemCaller(Endpoints.SHELL_UID)
        }
        DaemonAttachAccess.requireSystemCaller(Endpoints.SYSTEM_UID)
    }

    @Test
    fun `the supplied PID must be positive and equal the Binder PID`() {
        val uid = Endpoints.SYSTEM_UID
        assertThrows(SecurityException::class.java) {
            DaemonAttachAccess.requireMatchingCaller(pid = 0, uid = uid, callerPid = 0, callerUid = uid)
        }
        assertThrows(SecurityException::class.java) {
            DaemonAttachAccess.requireMatchingCaller(pid = 321, uid = uid, callerPid = 123, callerUid = uid)
        }
        DaemonAttachAccess.requireMatchingCaller(pid = 123, uid = uid, callerPid = 123, callerUid = uid)
    }

    @Test
    fun `the supplied UID must equal the Binder UID`() {
        assertThrows(SecurityException::class.java) {
            DaemonAttachAccess.requireMatchingCaller(
                pid = 123,
                uid = Endpoints.SHELL_UID,
                callerPid = 123,
                callerUid = Endpoints.SYSTEM_UID,
            )
        }
    }

    @Test
    fun `unsupported runtime is denied and Companion needs no Primary authority`() {
        val unexpectedQuery = { throw AssertionError("unexpected Primary authority query") }

        assertFalse(DaemonAttachAccess.targetAllowed(RuntimeRole.UNSUPPORTED, unexpectedQuery))
        assertTrue(DaemonAttachAccess.targetAllowed(RuntimeRole.COMPANION, unexpectedQuery))
    }

    @Test
    fun `Primary requires current management authority`() {
        assertFalse(DaemonAttachAccess.targetAllowed(RuntimeRole.PRIMARY) { false })
        assertTrue(DaemonAttachAccess.targetAllowed(RuntimeRole.PRIMARY) { true })
    }
}
