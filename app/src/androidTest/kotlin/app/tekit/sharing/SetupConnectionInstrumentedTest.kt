package app.tekit.sharing

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.tekit.BuildConfig
import app.tekit.DockActivity
import app.tekit.ManagementAuthority
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.currentUserId
import app.tekit.dock.DockController
import app.tekit.dock.DockTasks
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.CompanionOperation
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitches
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RecentTask
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.RpcError
import app.tekit.protocol.encodeJson
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class SetupConnectionInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TekitApplication
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun reinstallFromNetworkConnectsOnlyForTheForegroundRequest() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("setupConnectionSmoke") == "true")
        assertTrue("Setup connection smoke requires a debug Android 9 x86_64 emulator",
            BuildConfig.DEBUG && Build.VERSION.SDK_INT == 28 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"))
        val profileUser = requireNotNull(arguments.getString("managedProfileUser")?.toIntOrNull())
        assertTrue(profileUser in 1..Endpoints.MAX_USER_ID)
        assertEquals(profileUser, currentUserId())
        assertEquals(RuntimeRole.PRIMARY, app.role)
        assertTrue(ManagementAuthority(app).primaryAllowed())
        assertFalse(DaemonRegistry.isConnected() || DaemonRegistry.isAttaching())

        val runtime = app.primaryRuntime
        val intent = Intent(app, SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val settings = instrumentation.startActivitySync(intent) as SettingsActivity
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        val handoffs = AtomicInteger()
        val launchedSettings = mutableListOf<SettingsActivity>()
        val monitor = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.PRE_ON_CREATE) {
                when (activity) {
                    is PrimaryConnectionActivity -> handoffs.incrementAndGet()
                    is SettingsActivity -> launchedSettings.add(activity)
                }
            }
        }
        var connectionTestStarted = false
        try {
            awaitText(R.string.tab_network).click()
            assertTrue("The visible reinstall action must be disabled while Daemon is offline",
                generateSequence(awaitText(R.string.companion_reinstall_action)) { it.parent }.any { !it.isEnabled })
            val initial = runtime.state
            val expected = initial.copy(companionSetupIntent = CompanionSetupIntent.DONE)
            val file = app.createDeviceProtectedStorageContext().filesDir.resolve(AppStateStore.FILE_NAME)
            assertTrue(initial.companionInstalled)
            assertEquals(CompanionSetupIntent.PENDING, initial.companionSetupIntent)
            assertEquals(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false),
                runtime.sharedPrimaryPreferences)
            assertEquals(VpnState.Stopped, VpnController.state.value)
            assertEquals(PrimarySharingView.Inactive, runtime.statusSharing.view())
            assertNull(runtime.companionSession.value)
            assertTrue(outgoingGrants().isEmpty())
            connectionTestStarted = true
            instrumentation.runOnMainSync { lifecycle.addLifecycleCallback(monitor) }

            SetupDaemon(app.cacheDir, instrumentation.context.packageName).use { daemon ->
                DaemonRegistry.attach(daemon)
                // Reject the outstanding automatic setup and keep the explicit action pending.
                reply(daemon.nextSetup(), Methods.CompanionSetup, CompanionSetupResult(listOf(
                    CompanionSetupFailure(RpcError(ErrorCode.UNAVAILABLE, "automatic setup fixture")),
                )))
                withTimeout(WAIT_MS) { runtime.companionSetup.operation.first { it == null } }
                assertEquals(initial, runtime.state)
                assertEquals(1, daemon.setupCalls.get())

                awaitText(R.string.companion_reinstall_action, enabledAction = true).click()
                val pausedReply = daemon.nextSetup()
                assertEquals(2, daemon.setupCalls.get())
                awaitText(R.string.companion_installing)
                val task = settingsTask(settings)
                instrumentation.runOnMainSync {
                    assertTrue("Cannot background the original Settings task", settings.moveTaskToBack(true))
                }
                awaitActivityStage { lifecycle.getActivitiesInStage(Stage.RESUMED).none { it === settings } }
                task.moveToFront()
                awaitActivityStage {
                    settings.hasWindowFocus() && lifecycle.getActivitiesInStage(Stage.RESUMED).any { it === settings }
                }
                assertEquals(CompanionOperation.SETUP, runtime.companionSetup.operation.value)
                reply(pausedReply, Methods.CompanionSetup, CompanionSetupResult(emptyList()))
                awaitText(R.string.companion_reinstall_action, enabledAction = true)
                assertEquals(expected, AppStateCodec.decode(file.readText()))
                assertEquals(0, handoffs.get())
                assertEquals(PrimarySharingView.Inactive, runtime.statusSharing.view())
                assertNull(runtime.companionSession.value)
                assertTrue(outgoingGrants().isEmpty())

                awaitText(R.string.companion_reinstall_action, enabledAction = true).click()
                val foregroundReply = daemon.nextSetup()
                assertEquals(3, daemon.setupCalls.get())
                assertEquals(CompanionSetupIntent.PENDING, AppStateCodec.decode(file.readText()).companionSetupIntent)
                assertEquals(0, handoffs.get())
                reply(foregroundReply, Methods.CompanionSetup, CompanionSetupResult(emptyList()))
                val session = withTimeout(WAIT_MS) { runtime.companionSession.first { it != null } }
                awaitActivityStage {
                    settings.hasWindowFocus() && lifecycle.getActivitiesInStage(Stage.RESUMED).any { it === settings }
                }
                awaitText(R.string.companion_connection_connected, Direction.UP)
                assertEquals(session, runtime.companionSession.value)
                assertEquals(1, handoffs.get())
                assertEquals(3, daemon.setupCalls.get())
                assertEquals(expected, runtime.state)
                assertEquals(expected, AppStateCodec.decode(file.readText()))
                assertEquals(PrimarySharingView.Shared, runtime.statusSharing.view())
                val grant = outgoingGrants().single()
                assertTrue(grant.isReadPermission)
                assertFalse(grant.isWritePermission)
                val status = checkNotNull(parseStatusGrantPath(grant.uri.encodedPath.orEmpty()))
                assertEquals(profileUser, status.userId)
                assertEquals(status.token, runtime.statusSharing.connectionId())
                assertEquals(VpnState.Stopped, VpnController.state.value)
                verifyDockLosesDaemon(daemon)
            }
        } finally {
            instrumentation.runOnMainSync {
                lifecycle.removeLifecycleCallback(monitor)
                launchedSettings.forEach { it.finish() }
                settings.finish()
            }
            if (connectionTestStarted) {
                assertTrue("The smoke connection must be revoked", runtime.statusSharing.revoke())
                withTimeout(WAIT_MS) { runtime.companionSession.first { it == null } }
                assertTrue(outgoingGrants().isEmpty())
                assertFalse(DaemonRegistry.isConnected())
            }
        }
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitSetupConnection", "passed") })
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitDockSessionLoss", "passed") })
    }

    private suspend fun verifyDockLosesDaemon(daemon: SetupDaemon) {
        val task = By.pkg(app.packageName).textContains(DOCK_TASK_LABEL)
        val closeAll = By.pkg(app.packageName).text(app.getString(R.string.dock_close_all))
        fun awaitOfflineConsole(): UiObject2 {
            val console = awaitText(R.string.dock_console, enabledAction = true)
            assertFalse("Dock still offers the recent task after Binder death", device.hasObject(task))
            assertFalse("Dock still offers close all after Binder death", device.hasObject(closeAll))
            return console
        }

        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        val dock = openDock()
        try {
            assertTrue("Dock did not show the fixture task", device.wait(Until.hasObject(task), WAIT_MS) == true)
            assertTrue(
                "Dock did not enable close all",
                device.wait(Until.findObject(closeAll), WAIT_MS)?.isEnabled == true,
            )
            val ready = withTimeout(WAIT_MS) { DockController.state.first { it.thumbnails.isNotEmpty() } }
            val board = (ready.tasks as DockTasks.Ready).board
            val card = board.cards.single { it.title == DOCK_TASK_LABEL }
            val thumbnail = checkNotNull(ready.thumbnails[card.key]) { "Dock did not decode the fixture snapshot" }
            assertEquals(SNAPSHOT_WIDTH, thumbnail.image.width)
            assertEquals(SNAPSHOT_HEIGHT, thumbnail.image.height)
            assertTrue(DaemonRegistry.isConnected())

            daemon.disconnect()
            val offline = withTimeout(WAIT_MS) { DockController.state.first { it.tasks == DockTasks.Offline } }
            assertFalse(DaemonRegistry.isConnected())
            assertNull(offline.daemonGeneration)
            assertTrue("Dock kept the previous attachment's thumbnails", offline.thumbnails.isEmpty())
            awaitActivityStage("Dock to stay focused after Binder death") {
                dock.hasWindowFocus() && lifecycle.getActivitiesInStage(Stage.RESUMED).any { it === dock }
            }
            awaitOfflineConsole().click()
            awaitActivityStage("the offline Dock's console entry to open Settings") {
                dock.isFinishing && lifecycle.getActivitiesInStage(Stage.RESUMED)
                    .any { it is SettingsActivity && it.hasWindowFocus() }
            }
        } finally {
            instrumentation.runOnMainSync { dock.finish() }
        }

        val reopened = openDock()
        try {
            awaitActivityStage("the reopened offline Dock to gain focus") {
                reopened.hasWindowFocus() && lifecycle.getActivitiesInStage(Stage.RESUMED).any { it === reopened }
            }
            awaitOfflineConsole()
            assertEquals(DockTasks.Offline, DockController.state.value.tasks)
            assertTrue(DockController.state.value.thumbnails.isEmpty())
        } finally {
            instrumentation.runOnMainSync { reopened.finish() }
        }
    }

    private fun openDock() = instrumentation.startActivitySync(
        Intent(Intent.ACTION_ASSIST).setClass(app, DockActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
    ) as DockActivity

    private fun outgoingGrants() = app.contentResolver.outgoingPersistedUriPermissions.filter {
        it.uri.authority?.substringAfter('@') == profileStatusAuthority(app.packageName)
    }

    @Suppress("DEPRECATION")
    private fun settingsTask(settings: SettingsActivity): ActivityManager.AppTask {
        val tasks = checkNotNull(app.getSystemService(ActivityManager::class.java))
        return checkNotNull(tasks.appTasks.singleOrNull { it.taskInfo?.id == settings.taskId }) {
            "Cannot find the original Settings task"
        }
    }

    private fun awaitText(label: Int, scroll: Direction = Direction.DOWN, enabledAction: Boolean = false): UiObject2 {
        val title = app.getString(label)
        val selector = By.pkg(app.packageName).text(title)
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        do {
            try {
                val item = device.wait(Until.findObject(selector), 200L)
                if (item == null) {
                    device.findObject(By.pkg(app.packageName).scrollable(true))?.scroll(scroll, 0.5f)
                } else {
                    if (!enabledAction) return item
                    generateSequence(item) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
                        ?.let { return it }
                    SystemClock.sleep(100)
                }
            } catch (_: StaleObjectException) {
                // The Compose tree can change while changing windows or scrolling.
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("The current screen did not show ${if (enabledAction) "the enabled action " else ""}$title")
    }

    private fun awaitActivityStage(
        description: String = "Settings to reach the expected lifecycle state",
        reached: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = reached() }
            if (ready) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Timed out waiting for $description")
    }

    private class SetupDaemon(cacheDir: File, taskPackage: String) : IDaemonService.Default(), Closeable {
        val setupCalls = AtomicInteger()
        private val calls = Channel<IDaemonCallback>(Channel.UNLIMITED)
        private val token = TestBinder()
        private val uid = Process.myUid()
        private val pid = Process.myPid()
        private val recentTask = RecentTask(
            taskId = DOCK_TASK_ID,
            packageName = taskPackage,
            baseActivity = null,
            topActivity = null,
            label = DOCK_TASK_LABEL,
            lastActiveAt = System.currentTimeMillis(),
            running = true,
        )
        private val snapshot = createSnapshot(cacheDir)

        override fun asBinder(): IBinder = token

        override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
            when (method) {
                Methods.SystemHello.name -> reply(callback, Methods.SystemHello,
                    HelloResult(BuildConfig.PRODUCT_VERSION, pid, uid, DaemonState.SERVING))
                Methods.SystemStatus.name -> reply(callback, Methods.SystemStatus,
                    DaemonStatus(pid, uid, DaemonState.SERVING, BuildConfig.PRODUCT_VERSION, uid,
                        appConnected = true, cgroupDetached = false, lastError = null))
                Methods.SystemPolicy.name -> reply(callback, Methods.SystemPolicy, Unit)
                Methods.SystemPermissions.name -> reply(callback, Methods.SystemPermissions,
                    PermissionSnapshot(accessibility = true))
                Methods.TasksRecent.name -> reply(callback, Methods.TasksRecent, RecentTasks(listOf(recentTask)))
                Methods.UsageForeground.name -> reply(callback, Methods.UsageForeground,
                    ForegroundSwitches(System.currentTimeMillis(), emptyList()))
                Methods.CompanionSetup.name -> {
                    setupCalls.incrementAndGet()
                    check(calls.trySend(callback).isSuccess)
                }
                else -> callback.onFrame(FrameCodec.encode(Frame.Failure(1,
                    RpcError(ErrorCode.UNAVAILABLE, "Unsupported setup fixture RPC: $method"))))
            }
        }

        suspend fun nextSetup(): IDaemonCallback = withTimeout(WAIT_MS) { calls.receive() }

        override fun openTaskSnapshot(taskId: Int, result: Array<ParcelFileDescriptor?>): String {
            if (taskId != DOCK_TASK_ID) {
                return FrameCodec.encode(Frame.Failure(0, RpcError(ErrorCode.NOT_FOUND, "No fixture snapshot")))
            }
            result[0] = ParcelFileDescriptor.open(snapshot, ParcelFileDescriptor.MODE_READ_ONLY)
            return FrameCodec.encode(Frame.Response(0, JsonNull))
        }

        fun disconnect() = token.disconnect()

        override fun close() {
            disconnect()
            snapshot.delete()
        }
    }

    /** Delivers local Binder death to release the real registry attachment and any pending RPC. */
    private class TestBinder : Binder() {
        private val recipients = mutableSetOf<IBinder.DeathRecipient>()
        @Volatile private var alive = true

        override fun isBinderAlive(): Boolean = alive

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            synchronized(recipients) {
                if (!alive) throw DeadObjectException()
                recipients.add(recipient)
            }
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            synchronized(recipients) { recipients.remove(recipient) }

        fun disconnect() {
            val registered = synchronized(recipients) {
                alive = false
                recipients.toList().also { recipients.clear() }
            }
            registered.forEach { it.binderDied() }
        }
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val DOCK_TASK_ID = 43
        const val DOCK_TASK_LABEL = "Dock smoke task"
        const val SNAPSHOT_WIDTH = 32
        const val SNAPSHOT_HEIGHT = 48

        fun createSnapshot(cacheDir: File): File {
            val bitmap = Bitmap.createBitmap(SNAPSHOT_WIDTH, SNAPSHOT_HEIGHT, Bitmap.Config.ARGB_8888)
            val file = File.createTempFile("dock-session-", ".jpg", cacheDir)
            try {
                bitmap.eraseColor(Color.BLUE)
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                return file
            } catch (failure: Exception) {
                file.delete()
                throw failure
            } finally {
                bitmap.recycle()
            }
        }

        fun <R> reply(callback: IDaemonCallback, method: Method<*, R>, result: R) {
            callback.onFrame(FrameCodec.encode(Frame.Response(1, encodeJson(method.result, result))))
        }
    }
}
