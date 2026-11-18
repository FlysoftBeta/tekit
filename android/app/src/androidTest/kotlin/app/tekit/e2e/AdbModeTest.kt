package app.tekit.e2e

import app.tekit.EngConnection
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.NodeIds
import app.tekit.protocol.NodeState
import app.tekit.protocol.PackageWriteParams
import app.tekit.protocol.WorkMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AdbModeTest {
    @Test
    fun shellModeDisablesWrites() = runBlocking {
        val snapshot = topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }
        assertEquals(WorkMode.ADB, snapshot.mode)
        assertEquals(2000, snapshot.node(NodeIds.ENG).uid)
        assertEquals(NodeState.UNAVAILABLE, snapshot.node(NodeIds.CMDSRV).state)
        evidence("ADB eng uid=2000, cmdsrv UNAVAILABLE")
        expectRpcError(ErrorCode.UNSUPPORTED_MODE) {
            EngConnection.call(Methods.EngWriteFile, PackageWriteParams(APP, DEMO_PATH, "unexpected"))
        }
        expectRpcError(ErrorCode.UNSUPPORTED_MODE) {
            EngConnection.call(Methods.EngGetAlwaysOnVpn, Unit)
        }
    }
}
