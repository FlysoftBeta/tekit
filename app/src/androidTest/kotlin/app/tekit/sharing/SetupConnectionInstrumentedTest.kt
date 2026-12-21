package app.tekit.sharing

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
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
import app.tekit.currentUserId
import app.tekit.dock.DockController
import app.tekit.dock.DockTasks
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.CompanionOperation
import app.tekit.primary.CompanionRemovalCompletion
import app.tekit.primary.CompanionSetupCompletion
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Methods
import app.tekit.protocol.RecentTask
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.RpcError
import app.tekit.sharing.SmokeDaemon.Companion.reply
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.DockOpenMode
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
    private val runtime get() = app.primaryRuntime
    private val device by lazy { UiDevice.getInstance(instrumentation) }
    private val realCompanionRemoval = InstrumentationRegistry.getArguments().getString("realCompanionRemoval") == "true"

    @get:Rule
    val timeout: Timeout = Timeout.seconds(if (realCompanionRemoval) 240 else 120)

    @Test
    fun removesCompanionThroughTheReadyDaemon() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(realCompanionRemoval)
        requireDisposablePrimary(arguments, daemonOffline = false)
        val ready = withTimeoutOrNull(REMOVAL_SETTLE_MS) {
            // Instrumentation starts a new Primary process. Use the same refresh available in Settings.
            while (!runtime.daemonReady || !runtime.configLoaded) {
                runtime.refresh()
                delay(1_000)
            }
            true
        }
        assertTrue(
            "Primary did not recover its ready Daemon session. configLoaded=${runtime.configLoaded}, " +
                "status=${runtime.snapshot.statusText}, error=${runtime.snapshot.lastError}",
            ready == true,
        )
        val idle = withTimeoutOrNull(REMOVAL_SETTLE_MS) {
            runtime.companionSetup.operation.first { it == null }
            true
        }
        assertTrue("Companion setup did not settle before removal: ${runtime.snapshot.lastError}", idle == true)
        assertTrue(runtime.state.companionInstalled)
        assertFalse(runtime.state.vpnWanted)
        runtime.setDockOpenMode(DockOpenMode.HOME)

        assertEquals(CompanionRemovalCompletion.Removed, runtime.companionSetup.remove())
        val disconnected = withTimeoutOrNull(REMOVAL_SETTLE_MS) {
            runtime.companionSession.first { it == null }
            true
        }
        assertTrue("The Companion connection remained after uninstall", disconnected == true)
        val removed = runtime.state
        assertFalse(removed.companionInstalled)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, removed.companionSetupIntent)
        assertEquals(DockOpenMode.OFF, removed.dockOpenMode)
        assertState(removed)
        assertTrue(ManagementAuthority(app).primaryAllowed())
        assertTrue("Companion removal must leave the Daemon ready for Primary", runtime.daemonReady)

        runtime.stopDaemon()
        val detached = withTimeoutOrNull(REMOVAL_SETTLE_MS) {
            DaemonRegistry.attachments.first { it == null }
            true
        }
        assertTrue("Daemon did not detach after the explicit shutdown request", detached == true)
        reportPassed("tekitRealCompanionRemoval")
    }

    @Test
    fun hostCompanionInstallationRemainsPendingWithoutAttachment() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("hostCompanionPending") == "true")
        requireDisposablePrimary(arguments)

        val record = app.createDeviceProtectedStorageContext().filesDir.resolve(AppStateStore.FILE_NAME)
        val saved = AppStateCodec.decodeCurrentRecord(record.readBytes())
        assertFalse("Primary must have settled the host installer configuration", saved.installerConfigPending)
        assertTrue("Primary must save the confirmed Main User Companion installation", saved.companionInstalled)
        assertEquals(
            "Companion setup must remain pending after the attachment failure",
            CompanionSetupIntent.PENDING,
            saved.companionSetupIntent,
        )
        assertDisconnectedCompanion()
        reportPassed("tekitHostCompanionPending")
    }

    @Test
    fun reinstallFromNetworkConnectsOnlyForTheForegroundRequest() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("setupConnectionSmoke") == "true")
        val profileUser = requireDisposablePrimary(arguments)

        val settings = openSettings()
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
                val session = withTimeout(WAIT_MS) { runtime.companionSession.filterNotNull().first() }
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
                assertReadOnlyGrant(profileUser)
                assertEquals(VpnState.Stopped, VpnController.state.value)
                verifyDockLosesDaemon(daemon)
                assertEquals(session.id, runtime.companionSession.value?.id)
            }
        } finally {
            instrumentation.runOnMainSync {
                lifecycle.removeLifecycleCallback(monitor)
                launchedSettings.forEach { it.finish() }
                settings.finish()
            }
            if (connectionTestStarted) {
                revokeCompanion()
                assertFalse(DaemonRegistry.isConnected())
            }
        }
        reportPassed("tekitSetupConnection")
        reportPassed("tekitDockSessionLoss")
    }

    @Test
    fun rejectedRetryLeavesFirstSetupPending() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("prepareFirstSetupSmoke") == "true")
        requireDisposablePrimary(arguments)

        val settings = openSettings()
        try {
            awaitText(R.string.tab_network)
            val removed = runtime.state
            assertFalse(removed.companionInstalled)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, removed.companionSetupIntent)
            assertEquals(DockOpenMode.OFF, removed.dockOpenMode)
            assertState(removed)
            assertDisconnectedCompanion()

            SetupDaemon(app.cacheDir, instrumentation.context.packageName).use { daemon ->
                DaemonRegistry.attach(daemon)
                withTimeout(WAIT_MS) { runtime.snapshotFlow.first { it.daemonReady } }
                val attempt = async { runtime.companionSetup.retry() }
                val response = daemon.nextSetup()
                val pending = removed.copy(companionSetupIntent = CompanionSetupIntent.PENDING)
                assertState(pending)
                reply(response, Methods.CompanionSetup, CompanionSetupResult(listOf(
                    CompanionSetupFailure(RpcError(ErrorCode.UNAVAILABLE, REJECTED_FIRST_SETUP)),
                )))
                val failed = withTimeout(WAIT_MS) { attempt.await() } as CompanionSetupCompletion.Failed
                assertTrue(failed.message.contains(REJECTED_FIRST_SETUP))
                withTimeout(WAIT_MS) { runtime.companionSetup.operation.first { it == null } }
                assertEquals(1, daemon.setupCalls.get())
                assertState(pending)
                assertDisconnectedCompanion()
            }
            assertFalse(DaemonRegistry.isConnected())
        } finally {
            instrumentation.runOnMainSync { settings.finish() }
        }
        reportPassed("tekitFirstSetupPending")
    }

    @Test
    fun firstAutomaticSetupConnectsFromResumedSettings() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("firstSetupConnectionSmoke") == "true")
        val profileUser = requireDisposablePrimary(arguments)

        val settings = openSettings()
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        val connections = mutableListOf<PrimaryConnectionActivity>()
        val handoffs = AtomicInteger()
        val monitor = ActivityLifecycleCallback { activity, stage ->
            if (activity is PrimaryConnectionActivity && stage == Stage.PRE_ON_CREATE) {
                connections.add(activity)
                if (activity.intent.getBooleanExtra(EXTRA_CONNECT_COMPANION, false)) handoffs.incrementAndGet()
            }
        }
        fun awaitSettingsResumed() = awaitActivityStage {
            settings.hasWindowFocus() && lifecycle.getActivitiesInStage(Stage.RESUMED).any { it === settings }
        }

        var monitoring = false
        try {
            awaitText(R.string.tab_network)
            awaitSettingsResumed()
            val pending = runtime.state
            assertFalse(pending.companionInstalled)
            assertEquals(CompanionSetupIntent.PENDING, pending.companionSetupIntent)
            assertState(pending)
            assertDisconnectedCompanion()
            instrumentation.runOnMainSync { lifecycle.addLifecycleCallback(monitor) }
            monitoring = true

            SetupDaemon(app.cacheDir, instrumentation.context.packageName).use { daemon ->
                DaemonRegistry.attach(daemon)
                val response = daemon.nextSetup()
                assertEquals(CompanionOperation.SETUP, runtime.companionSetup.operation.value)
                assertState(pending)
                assertDisconnectedCompanion()
                awaitSettingsResumed()
                assertEquals(0, handoffs.get())
                reply(response, Methods.CompanionSetup, CompanionSetupResult(emptyList()))

                val session = withTimeout(WAIT_MS) { runtime.companionSession.filterNotNull().first() }
                awaitSettingsResumed()
                awaitText(R.string.tab_network).click()
                awaitText(R.string.companion_connection_connected)
                assertEquals(session, runtime.companionSession.value)
                assertEquals(1, handoffs.get())
                assertEquals(1, daemon.setupCalls.get())
                val installed = pending.copy(companionInstalled = true, companionSetupIntent = CompanionSetupIntent.DONE)
                assertState(installed)
                assertEquals(PrimarySharingView.Shared, runtime.statusSharing.view())
                assertReadOnlyGrant(profileUser)
                assertEquals(VpnState.Stopped, VpnController.state.value)

                awaitText(R.string.status_sharing_outgoing, enabledAction = true).click()
                awaitText(R.string.status_sharing_revoke, enabledAction = true).click()
                awaitText(R.string.status_sharing_unpaired)
                assertDisconnectedCompanion()
                assertState(installed)

                awaitText(R.string.status_sharing_pair_action, enabledAction = true).click()
                awaitText(R.string.status_sharing_shared)
                val replacement = withTimeout(WAIT_MS) { runtime.companionSession.filterNotNull().first() }
                assertTrue("Reconnecting must create a new session", session.id != replacement.id)
                assertReadOnlyGrant(profileUser)
                assertState(installed)
                assertEquals(1, handoffs.get())
            }
            assertFalse(DaemonRegistry.isConnected())
        } finally {
            instrumentation.runOnMainSync {
                lifecycle.removeLifecycleCallback(monitor)
                connections.forEach { it.finish() }
                settings.finish()
            }
            if (monitoring) revokeCompanion()
        }
        reportPassed("tekitFirstSetupConnection")
    }

    private fun requireDisposablePrimary(arguments: Bundle, daemonOffline: Boolean = true): Int {
        assertTrue("Setup connection smoke requires a debug Android 9 x86_64 emulator",
            BuildConfig.DEBUG && Build.VERSION.SDK_INT == 28 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"))
        val profileUser = requireNotNull(arguments.getString("managedProfileUser")?.toIntOrNull())
        assertTrue(profileUser in 1..Endpoints.MAX_USER_ID)
        assertEquals(profileUser, currentUserId())
        assertEquals(RuntimeRole.PRIMARY, app.role)
        assertTrue(ManagementAuthority(app).primaryAllowed())
        if (daemonOffline) assertFalse(DaemonRegistry.isConnected() || DaemonRegistry.isAttaching())
        return profileUser
    }

    private fun openSettings() = instrumentation.startActivitySync(
        Intent(app, SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
    ) as SettingsActivity

    private fun assertState(expected: AppState) {
        val file = app.createDeviceProtectedStorageContext().filesDir.resolve(AppStateStore.FILE_NAME)
        assertTrue(runtime.configLoaded)
        assertEquals(expected, AppStateCodec.decode(file.readText()))
        assertEquals(expected, runtime.state)
    }

    private fun revokeCompanion() {
        val expected = runtime.state
        assertTrue("The smoke connection must be revoked", runtime.statusSharing.revoke())
        assertDisconnectedCompanion()
        assertState(expected)
    }

    private fun assertDisconnectedCompanion() {
        assertNull(runtime.companionSession.value)
        assertEquals(PrimarySharingView.Inactive, runtime.statusSharing.view())
        assertTrue(outgoingGrants().isEmpty())
    }

    private fun assertReadOnlyGrant(profileUser: Int) {
        val grant = outgoingGrants().single()
        assertTrue(grant.isReadPermission)
        assertFalse(grant.isWritePermission)
        val status = checkNotNull(parseStatusGrantPath(grant.uri.encodedPath.orEmpty()))
        assertEquals(profileUser, status.userId)
        assertEquals(status.token, runtime.statusSharing.connectionId())
    }

    private fun reportPassed(marker: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString(marker, "passed") })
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

    private class SetupDaemon(cacheDir: File, taskPackage: String) : SmokeDaemon() {
        val setupCalls = AtomicInteger()
        private val calls = Channel<IDaemonCallback>(Channel.UNLIMITED)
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

        override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
            when (method) {
                Methods.TasksRecent.name -> reply(callback, Methods.TasksRecent, RecentTasks(listOf(recentTask)))
                Methods.CompanionSetup.name -> {
                    setupCalls.incrementAndGet()
                    check(calls.trySend(callback).isSuccess)
                }
                else -> super.call(method, paramsJson, callback)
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

        override fun close() {
            super.close()
            snapshot.delete()
        }
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val REMOVAL_SETTLE_MS = 45_000L
        const val REJECTED_FIRST_SETUP = "Smoke fixture did not confirm Companion setup"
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
    }
}
