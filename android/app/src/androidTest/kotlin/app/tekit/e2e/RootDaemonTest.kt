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
import app.tekit.protocol.WorkMode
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

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RootDaemonTest {
    @Test
    fun rootAttachedWithoutAdb() = runBlocking {
        val snapshot = topology()
        assertEquals(WorkMode.ROOT, snapshot.mode)
        assertEquals(0, snapshot.node(NodeIds.ENG).uid)
        assertEquals(NodeState.ONLINE, snapshot.node(NodeIds.ENG).state)
        assertEquals(NodeState.OFFLINE, snapshot.node(NodeIds.ADB).state)
        assertEquals(NodeState.OFFLINE, snapshot.node(NodeIds.CMDSRV).state)
        evidence("ROOT eng ONLINE, adb and cmdsrv OFFLINE")
    }

    @Test
    fun adbOnline() = runBlocking {
        val adb = topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }.node(NodeIds.ADB)
        assertEquals(2000, adb.uid)
        evidence("adb ONLINE pid=${adb.pid} uid=${adb.uid}")
    }

    @Test
    fun resolveAppUid() = runBlocking {
        topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }
        val uid = EngConnection.call(Methods.EngResolveUid, appPackage).uid
        assertEquals(Process.myUid(), uid)
        val packageUid = requireNotNull(InstrumentationRegistry.getArguments().getString("appUid")).toInt()
        assertEquals(packageUid, uid)
        evidence("eng.resolveUid=$uid, package manager and App uid=$packageUid")
    }

    @Test
    fun packageFileAndIdentity() = runBlocking {
        topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }
        val content = "tekit emulator verification\n"
        val write = EngConnection.call(Methods.EngWriteFile, PackageWriteParams(APP, DEMO_PATH, content))
        assertEquals(DEMO_PATH, write.path)
        assertEquals(content.toByteArray().size.toLong(), write.bytes)
        val snapshot = topology {
            it.hasState(NodeIds.CMDSRV, NodeState.ONLINE) && it.hasState(privId, NodeState.ONLINE)
        }
        val read = EngConnection.call(Methods.EngReadFile, PackageFileParams(APP, DEMO_PATH))
        assertEquals(content, read.content)
        val identity = EngConnection.call(Methods.EngPrivWhoami, appPackage)
        assertEquals(Process.myUid(), identity.uid)
        assertEquals(Process.myUid(), identity.gid)
        assertEquals(snapshot.node(privId).pid, identity.pid)
        evidence("cmdsrv and $privId ONLINE, file round-trip, priv uid/gid=${identity.uid}/${identity.gid}")
    }

    @Test
    fun pingAllNodes() = runBlocking {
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
        }
        evidence(reports.joinToString { "${it.nodeId}=${it.rttMs}ms" })
    }

    @Test
    fun closePriv() = runBlocking {
        topology { it.hasState(privId, NodeState.ONLINE) }
        EngConnection.call(Methods.EngClosePriv, appPackage)
        topology { it.nodes.none { node -> node.id == privId } }
        evidence("$privId removed from topology")
    }

    @Test
    fun stopCmdSrv() = runBlocking {
        topology { it.hasState(NodeIds.CMDSRV, NodeState.ONLINE) }
        EngConnection.call(Methods.EngStopCmdSrv, Unit)
        topology { it.hasState(NodeIds.CMDSRV, NodeState.OFFLINE) }
        evidence("cmdsrv OFFLINE")
    }

    @Test
    fun adbOffline() = runBlocking {
        topology { it.hasState(NodeIds.ADB, NodeState.OFFLINE) }
        expectRpcError(ErrorCode.UNAVAILABLE) { EngConnection.call(Methods.EngResolveUid, appPackage) }
    }

    @Test
    fun engCrashDisconnects() = runBlocking {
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
    fun engRestartReattaches() = runBlocking {
        assertEquals(Connection.Disconnected, EngConnection.state.value.connection)
        hostCheck("restart-eng")
        val snapshot = topology { it.hasState(NodeIds.ADB, NodeState.ONLINE) }
        assertEquals(WorkMode.ROOT, snapshot.mode)
        assertTrue(snapshot.hasState(NodeIds.CMDSRV, NodeState.OFFLINE))
        assertNotNull(snapshot.node(NodeIds.ENG).pid)
        evidence("Same App pid=${Process.myPid()} attached to eng pid=${snapshot.node(NodeIds.ENG).pid}")
    }
}
