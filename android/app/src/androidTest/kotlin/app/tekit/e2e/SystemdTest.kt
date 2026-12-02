package app.tekit.e2e

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Process
import android.provider.Settings
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.DisplayTrial
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.Methods
import app.tekit.protocol.Role
import app.tekit.protocol.RecentTask
import app.tekit.protocol.RpcException
import app.tekit.protocol.TaskParams
import app.tekit.protocol.TaskThumbnail
import app.tekit.SystemdConnection
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

    /** The dock's data path: list the system recents, bring a task to the front, remove it. */
    @Test
    fun systemd13RecentTasksFollowTheSystem() = runBlocking {
        awaitSystemdStatus()
        val startedAt = System.currentTimeMillis()
        appContext.startActivity(
            Intent(Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        )
        val task = awaitRecentTask { it.packageName == SETTINGS_PACKAGE }
            ?: error("the settings task never appeared in systemd.recentTasks")
        assertTrue("the recent task must carry wall-clock time", task.lastActiveAt > 1_600_000_000_000)
        evidence("recent task ${task.taskId} ${task.baseActivity} running=${task.running} label=${task.label}")

        SystemdConnection.call(Methods.SystemdTaskStart, TaskParams(task.taskId))
        evidence("systemd.taskStart brought task ${task.taskId} to the front")

        // Leaving the task makes the system snapshot it; the persister writes the file shortly after.
        appContext.startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val thumbnail = withTimeoutOrNull(10_000) {
            var reply: TaskThumbnail? = null
            while (reply == null) {
                reply = try {
                    SystemdConnection.call(Methods.SystemdTaskThumbnail, TaskParams(task.taskId))
                } catch (failure: RpcException) {
                    if (failure.code != ErrorCode.NOT_FOUND) throw failure
                    delay(300)
                    null
                }
            }
            reply
        } ?: error("task ${task.taskId} never got a snapshot")
        val jpeg = Base64.getDecoder().decode(thumbnail.jpegBase64)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)) { "the thumbnail must be a JPEG" }
        assertTrue(maxOf(bitmap.width, bitmap.height) <= 960)
        evidence("task ${task.taskId} thumbnail ${bitmap.width}x${bitmap.height}, ${jpeg.size} bytes")
        val missing = try {
            SystemdConnection.call(Methods.SystemdTaskThumbnail, TaskParams(Int.MAX_VALUE))
            null
        } catch (failure: RpcException) {
            failure.code
        }
        assertEquals(ErrorCode.NOT_FOUND, missing)

        val switches = SystemdConnection.call(
            Methods.SystemdForegroundSwitches,
            ForegroundSwitchesParams(since = startedAt, ignoredActivities = emptyList()),
        )
        assertTrue("the window ends now", switches.until >= task.lastActiveAt)
        assertTrue(
            "the settings resume must be a switch: ${switches.switches}",
            switches.switches.any { it.packageName == SETTINGS_PACKAGE && it.at >= startedAt },
        )
        assertTrue(
            "consecutive switches name different packages",
            switches.switches.zipWithNext().all { (a, b) -> a.packageName != b.packageName },
        )
        evidence("foreground switches since the test began: ${switches.switches.map { it.packageName }}")

        SystemdConnection.call(Methods.SystemdTaskRemove, TaskParams(task.taskId))
        val gone = withTimeoutOrNull(10_000) {
            while (recentTasks().any { it.taskId == task.taskId }) delay(300)
            true
        } ?: false
        assertTrue("task ${task.taskId} must leave the recents after systemd.taskRemove", gone)
        SystemdConnection.call(Methods.SystemdTaskRemove, TaskParams(task.taskId))
        evidence("task ${task.taskId} removed; removing it again succeeds")
    }

    private suspend fun recentTasks(): List<RecentTask> =
        SystemdConnection.call(Methods.SystemdRecentTasks, Unit).tasks

    private suspend fun awaitRecentTask(match: (RecentTask) -> Boolean): RecentTask? =
        withTimeoutOrNull(15_000) {
            var found = recentTasks().firstOrNull(match)
            while (found == null) {
                delay(300)
                found = recentTasks().firstOrNull(match)
            }
            found
        }

    /** A density is kept only when confirmed; cancelling and the timeout both undo it. */
    @Test
    fun systemd18DisplayDensityTrialIsUndoneUnlessConfirmed() = runBlocking {
        awaitSystemdStatus()
        val baseline = SystemdConnection.call(
            Methods.SystemdDisplayBaseline,
            DisplayBaselineParams(measure = true),
        ).density
        val trial = DisplayDensityParams(baseline * 10 / 11)
        awaitDensity(baseline)

        SystemdConnection.call(Methods.SystemdDisplayTry, trial)
        awaitDensity(trial.density)
        SystemdConnection.call(Methods.SystemdDisplayCancel, Unit)
        awaitDensity(baseline)

        SystemdConnection.call(Methods.SystemdDisplayTry, trial)
        awaitDensity(trial.density)
        delay(DisplayTrial.TIMEOUT_MS)
        awaitDensity(baseline)
        val late = try {
            SystemdConnection.call(Methods.SystemdDisplayConfirm, Unit)
            null
        } catch (failure: RpcException) {
            failure.code
        }
        assertEquals(ErrorCode.NOT_FOUND, late)

        SystemdConnection.call(Methods.SystemdDisplayTry, trial)
        SystemdConnection.call(Methods.SystemdDisplayConfirm, Unit)
        delay(DisplayTrial.TIMEOUT_MS + 1_000)
        awaitDensity(trial.density)
        SystemdConnection.call(Methods.SystemdDisplayTry, DisplayDensityParams(baseline))
        SystemdConnection.call(Methods.SystemdDisplayConfirm, Unit)
        awaitDensity(baseline)
        evidence("density baseline $baseline; trial ${trial.density} undone, then kept")
    }

    private suspend fun awaitDensity(expected: Int) {
        val reached = withTimeoutOrNull(5_000) {
            while (appContext.resources.configuration.densityDpi != expected) delay(100)
            true
        }
        assertEquals("density must become $expected, is ${appContext.resources.configuration.densityDpi}", true, reached)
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
    fun systemd17DeployStateIsAbsentOnAPlainDaemon() = runBlocking {
        awaitSystemdStatus()
        try {
            val input = SystemdConnection.call(Methods.SystemdDeployConfig, Unit)
            fail("a plain daemon must not expose a deployment input: $input")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.NOT_FOUND, failure.code)
            evidence("systemd.deployConfig absent as expected: ${failure.message}")
        }
        try {
            val status = SystemdConnection.call(Methods.SystemdDeployStatus, Unit)
            fail("a plain daemon must not expose a deployment status: ${status.phase}")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.NOT_FOUND, failure.code)
            evidence("systemd.deployStatus absent as expected: ${failure.message}")
        }
    }

    private companion object {
        const val SETTINGS_PACKAGE = "com.android.settings"
    }

    private fun readComm(pid: Int): String? = try {
        File("/proc/$pid/comm").readText().trim().takeIf { it.isNotEmpty() }
    } catch (failure: IOException) {
        null
    }
}
