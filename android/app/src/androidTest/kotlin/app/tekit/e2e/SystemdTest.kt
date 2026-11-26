package app.tekit.e2e

import android.os.Process
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.SystemdConnection
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Exercises the teksystemd chain on the emulator: the host driver starts teksystemd, teksystemd
 * launches tekrootd through FakeCmdSkt (an abstract `cmd_skt` server run as root), and the App only
 * talks to the daemon through the `app.tekit.bridge` provider attach.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SystemdTest {
    @Test
    fun systemd10AppAttachesToDaemon() = runBlocking {
        val state = awaitSystemdConnection()
        val status = awaitSystemdStatus()
        assertEquals(Endpoints.PROTOCOL_VERSION, status.protocolVersion)
        assertTrue(
            "Unexpected daemon uid ${status.uid}",
            status.uid == 0 || status.uid == 1000 || status.uid == 2000,
        )
        evidence("attached to teksystemd pid=${status.pid} uid=${status.uid}, App uid=${Process.myUid()}")
        assertNotNull(state.connection)
    }

    @Test
    fun systemd11StatusHasRootdRunningAsRoot() = runBlocking {
        val status = awaitSystemdStatus()
        val rootd = checkNotNull(status.rootd) { "systemd.status must carry the rootd state" }
        assertEquals("tekrootd runs as root in the emulator", 0, rootd.uid)
        assertTrue(rootd.pid > 0)
        val comm = readComm(rootd.pid)
        evidence("rootd pid=${rootd.pid} uid=${rootd.uid} comm=${comm ?: "unreadable"} helpers=${rootd.helpers.size}")
        if (comm != null) assertEquals("tekrootd", comm)
    }

    @Test
    fun systemd12PingIdentifiesTheDaemonProcess() = runBlocking {
        awaitSystemdStatus()
        val ping = SystemdConnection.call(Methods.Ping, Unit)
        assertEquals(Role.SYSTEMD, ping.role)
        assertEquals("teksystemd", ping.processName)
        assertTrue(ping.uptimeMs >= 0)
        evidence("ping ${ping.role} pid=${ping.pid} uid=${ping.uid} processName=${ping.processName}")
    }

    @Test
    fun systemd13MdmPackagesDegradesWithoutTheOemApps() = runBlocking {
        try {
            val packages = SystemdConnection.call(Methods.SystemdMdmPackages, Unit).packages
            evidence("systemd.mdmPackages returned ${packages.size} package(s)")
        } catch (failure: RpcException) {
            assertEquals(
                "Without the OEM MDM apps the daemon must answer unavailable",
                ErrorCode.UNAVAILABLE,
                failure.code,
            )
            evidence("systemd.mdmPackages unavailable as expected: ${failure.message}")
        }
    }

    @Test
    fun systemd14DetachAndReattachAfterDaemonRestart() = runBlocking {
        awaitSystemdStatus()
        hostCheck("systemd-restart")
        awaitDaemonDisconnect()
        evidence("App pid=${Process.myPid()} detached after the daemon was killed")
        val reattached = awaitSystemdConnection()
        val status = awaitSystemdStatus()
        assertNotNull(reattached.connection)
        assertTrue(status.pid > 0)
        evidence("App pid=${Process.myPid()} reattached to teksystemd pid=${status.pid}")
    }

    @Test
    fun systemd15ReconnectedDaemonStillOwnsRootd() = runBlocking {
        val status = awaitSystemdStatus()
        val rootd = checkNotNull(status.rootd) { "the reconnected daemon must report its rootd" }
        assertEquals(0, rootd.uid)
        val comm = readComm(rootd.pid)
        evidence("after reconnect rootd pid=${rootd.pid} uid=${rootd.uid} comm=${comm ?: "unreadable"}")
    }

    @Test
    fun systemd16BootstrapConfigIsReadableOrAbsent() = runBlocking {
        awaitSystemdStatus()
        try {
            val config = SystemdConnection.call(Methods.SystemdBootstrapConfig, Unit)
            assertEquals(3, config.version)
            evidence("bootstrap config version=${config.version} catalogs=${config.appConfig.catalogs.size}")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.NOT_FOUND, failure.code)
            evidence("no bootstrap config (plain daemon): ${failure.message}")
        }
    }

    private fun readComm(pid: Int): String? = try {
        File("/proc/$pid/comm").readText().trim().takeIf { it.isNotEmpty() }
    } catch (failure: IOException) {
        null
    }
}
