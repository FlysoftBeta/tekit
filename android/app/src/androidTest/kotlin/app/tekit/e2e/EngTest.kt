package app.tekit.e2e

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.Connection
import app.tekit.EngConnection
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.NodeIds
import app.tekit.protocol.NodeState
import app.tekit.protocol.PackageFileParams
import app.tekit.protocol.PackageWriteParams
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Exercises the fixed daemon chain on an emulator. `cmd_skt` is provided by FakeCmdSkt, which the
 * host driver starts as root, so eng really does start cmdsrv through the abstract command socket.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class EngTest {
    @Test
    fun eng10EngAttached() = runBlocking {
        val snapshot = topology()
        assertEquals(0, snapshot.node(NodeIds.ENG).uid)
        assertEquals(NodeState.ONLINE, snapshot.node(NodeIds.ENG).state)
        assertEquals(NodeState.OFFLINE, snapshot.node(NodeIds.CMDSRV).state)
        evidence("eng uid=0 ONLINE, cmdsrv OFFLINE")
    }

    @Test
    fun eng11AdbOnline() = runBlocking {
        val adb = topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }.node(NodeIds.ADB)
        assertEquals(2000, adb.uid)
        evidence("adb ONLINE pid=${adb.pid} uid=${adb.uid}")
    }

    @Test
    fun eng12ResolveUid() = runBlocking {
        val uid = EngConnection.call(Methods.EngResolveUid, appPackage).uid
        assertEquals(Process.myUid(), uid)
        val packageUid = requireNotNull(InstrumentationRegistry.getArguments().getString("appUid")).toInt()
        assertEquals(packageUid, uid)
        evidence("eng.resolveUid=$uid, package manager and App uid=$packageUid")
    }

    @Test
    fun eng13PackageFileAndIdentity() = runBlocking {
        val content = "tekit emulator verification\n"
        val write = EngConnection.call(Methods.EngWriteFile, PackageWriteParams(APP, E2E_FILE, content))
        assertEquals(E2E_FILE, write.path)
        assertEquals(content.toByteArray().size.toLong(), write.bytes)
        val snapshot = topology {
            it.hasState(NodeIds.CMDSRV, NodeState.ONLINE) && it.hasState(privId, NodeState.ONLINE)
        }
        val read = EngConnection.call(Methods.EngReadFile, PackageFileParams(APP, E2E_FILE))
        assertEquals(content, read.content)
        val identity = EngConnection.call(Methods.EngPrivWhoami, appPackage)
        assertEquals(Process.myUid(), identity.uid)
        assertEquals(Process.myUid(), identity.gid)
        assertEquals(snapshot.node(privId).pid, identity.pid)
        assertTrue(identity.context.isNotBlank())
        evidence("cmdsrv started through cmd_skt, $privId ONLINE, file round-trip, priv uid/gid=${identity.uid}/${identity.gid}, context=${identity.context}")
    }

    @Test
    fun eng14PingAllNodes() = runBlocking {
        val snapshot = topology {
            it.hasState(NodeIds.ADB, NodeState.ONLINE) &&
                it.hasState(NodeIds.CMDSRV, NodeState.ONLINE) && it.hasState(privId, NodeState.ONLINE)
        }
        val reports = EngConnection.call(Methods.EngPingAll, Unit)
        assertEquals(snapshot.nodes.map { it.id }.sorted(), reports.map { it.nodeId }.sorted())
        for (report in reports) {
            val node = snapshot.node(report.nodeId)
            assertNull(report.error)
            assertNotNull(report.rttMs)
            assertEquals(node.role, report.result?.role)
            assertEquals(node.pid, report.result?.pid)
            assertEquals(node.uid, report.result?.uid)
            assertTrue(report.result?.context.orEmpty().isNotBlank())
        }
        evidence(reports.joinToString { "${it.nodeId}=${it.rttMs}ms" })
    }

    @Test
    fun eng15ClosePriv() = runBlocking {
        topology { it.hasState(privId, NodeState.ONLINE) }
        EngConnection.call(Methods.EngClosePriv, appPackage)
        topology { it.nodes.none { node -> node.id == privId } }
        evidence("$privId removed from topology")
    }

    @Test
    fun eng16StopCmdSrv() = runBlocking {
        topology { it.hasState(NodeIds.CMDSRV, NodeState.ONLINE) }
        EngConnection.call(Methods.EngStopCmdSrv, Unit)
        topology { it.hasState(NodeIds.CMDSRV, NodeState.OFFLINE) }
        evidence("cmdsrv OFFLINE")
    }

    @Test
    fun eng17AdbOffline() = runBlocking {
        topology { it.hasState(NodeIds.ADB, NodeState.OFFLINE) }
        // UID resolution goes through the package manager directly, so it keeps working.
        assertEquals(Process.myUid(), EngConnection.call(Methods.EngResolveUid, appPackage).uid)
        evidence("adb OFFLINE; eng.resolveUid still works")
    }

    @Test
    fun eng18EngCrashDisconnects() = runBlocking {
        topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }
        val priv = EngConnection.call(Methods.EngOpenPriv, appPackage)
        val snapshot = topology { it.hasState(privId, NodeState.ONLINE) }
        evidence("App pid=${Process.myPid()}, eng pid=${snapshot.node(NodeIds.ENG).pid}, priv pid=${priv.pid}")
        hostCheck("kill-eng")
        val disconnected = withTimeout(5_000) {
            EngConnection.state.first { it.connection == Connection.Disconnected }
        }
        assertNull(disconnected.topology)
        evidence("App pid=${Process.myPid()} disconnected after eng SIGKILL")
        hostCheck("eng-disconnected")
    }

    @Test
    fun eng19EngRestartReattaches() = runBlocking {
        assertEquals(Connection.Disconnected, EngConnection.state.value.connection)
        hostCheck("restart-eng")
        val snapshot = topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }
        assertTrue(snapshot.hasState(NodeIds.CMDSRV, NodeState.OFFLINE))
        assertNotNull(snapshot.node(NodeIds.ENG).pid)
        evidence("Same App pid=${Process.myPid()} attached to eng pid=${snapshot.node(NodeIds.ENG).pid}")
    }
}
