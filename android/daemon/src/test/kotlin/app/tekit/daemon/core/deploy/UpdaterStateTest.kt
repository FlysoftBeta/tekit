package app.tekit.daemon.core.deploy

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.transient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterStateTest {
    private fun status(phase: UpdatePhase) = UpdateStatus(phase, null, 5, "0.5", 1L)

    @Test
    fun `loading answers unavailable and reports no status`() {
        val failure = assertThrows(RpcException::class.java) { UpdaterState.Loading.loaded() }
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        assertTrue(failure.code.transient)
        assertNull(UpdaterState.Loading.statusOrNull())
    }

    @Test
    fun `an unreadable record keeps its code and says why`() {
        val state = UpdaterState.Unreadable(RpcException(ErrorCode.IO_ERROR, "disk gone"))
        val failure = assertThrows(RpcException::class.java) { state.loaded() }
        assertEquals(ErrorCode.IO_ERROR, failure.code)
        assertTrue(failure.message!!.contains("disk gone"))
        assertNull(state.statusOrNull())
    }

    @Test
    fun `a loaded state hands out its status and upload`() {
        val upload = UploadSession(5, "0.5")
        val state = UpdaterState.Loaded(status(UpdatePhase.PREPARING), upload)
        assertSame(state, state.loaded())
        assertEquals(UpdatePhase.PREPARING, state.statusOrNull()?.phase)
        assertSame(upload, state.upload)
    }

    @Test
    fun `an upload only exists while preparing`() {
        assertThrows(IllegalArgumentException::class.java) {
            UpdaterState.Loaded(status(UpdatePhase.SWITCHING), UploadSession(5, "0.5"))
        }
        assertNull(UpdaterState.Loaded(status(UpdatePhase.IDLE)).upload)
    }
}
