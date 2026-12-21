package app.tekit.sharing

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import app.tekit.BuildConfig
import app.tekit.ManagementAuthority
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.bridge.IDaemonCallback
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.CompanionOperation
import app.tekit.protocol.CompanionRemoveFailure
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.decodeParams
import app.tekit.sharing.SmokeDaemon.Companion.reply
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.DockOpenMode
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.ui.RemovalAction
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class DockHomeInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TekitApplication
    private val runtime get() = app.primaryRuntime
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @Test
    fun confirmedCompanionRemovalTurnsOffHomeOpening() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("dockHomeSmoke") == "true")
        requireDisposablePrimary()
        withSettings {
            assertIdlePrimary()
            val initial = runtime.state
            assertTrue(initial.companionInstalled)
            assertEquals(CompanionSetupIntent.DONE, initial.companionSetupIntent)
            assertState(initial)

            RemovalDaemon().use { daemon ->
                DaemonRegistry.attach(daemon)
                daemon.awaitPolicy(initial.toDevicePolicy())
                withTimeout(WAIT_MS) { runtime.snapshotFlow.first { it.daemonReady } }
                awaitText(R.string.tab_device).click()

                val off = initial.copy(dockOpenMode = DockOpenMode.OFF)
                // The cross-profile smoke can leave Home selected in the saved record.
                if (initial.dockOpenMode != DockOpenMode.OFF) {
                    selectOpeningMode(R.string.dock_open_off)
                    withTimeout(WAIT_MS) { runtime.snapshotFlow.first { it.state == off } }
                    awaitText(R.string.dock_open_off)
                    daemon.awaitPolicy(off.toDevicePolicy())
                    assertState(off)
                }

                selectOpeningMode(R.string.dock_open_home)
                val home = off.copy(dockOpenMode = DockOpenMode.HOME)
                assertTrue(home.toDevicePolicy().dockAssistant)
                daemon.awaitPolicy(home.toDevicePolicy())
                awaitText(R.string.dock_open_home)
                assertState(home)

                awaitText(R.string.tab_maintenance).click()
                val uncertainReply = confirmRemoval(daemon)
                val manualHome = home.copy(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)
                assertEquals(CompanionOperation.REMOVE, runtime.companionSetup.operation.value)
                assertState(manualHome)
                reply(uncertainReply, Methods.CompanionRemove, CompanionRemoveResult(listOf(
                    CompanionRemoveFailure(RpcError(ErrorCode.TIMEOUT, UNCERTAIN_REMOVAL)),
                )))
                awaitText(UNCERTAIN_REMOVAL, contains = true)
                awaitText(R.string.got_it, enabledAction = true).click()
                awaitText(R.string.tab_device).click()
                awaitText(R.string.dock_open_home, scroll = Direction.UP)
                assertState(manualHome)
                assertEquals(home.toDevicePolicy(), daemon.policy.value)

                awaitText(R.string.tab_maintenance).click()
                val confirmedReply = confirmRemoval(daemon)
                assertState(manualHome)
                assertEquals(home.toDevicePolicy(), daemon.policy.value)
                reply(confirmedReply, Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
                val removed = manualHome.copy(companionInstalled = false, dockOpenMode = DockOpenMode.OFF)
                assertFalse(removed.toDevicePolicy().dockAssistant)
                daemon.awaitPolicy(removed.toDevicePolicy())
                awaitText(R.string.companion_installation_unconfirmed, scroll = Direction.UP)
                assertState(removed)
                assertHomeUnavailable()
                assertNull(runtime.companionSession.value)
            }
            assertFalse(DaemonRegistry.isConnected())
        }
        reportPassed("tekitDockHomeRemoval")
    }

    @Test
    fun restartReloadsTheConfirmedRemovalAndOffMode() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("dockHomeRestart") == "true" && arguments.getString("dockHomeSmoke") != "true")
        requireDisposablePrimary()
        withSettings {
            assertIdlePrimary()
            val restored = runtime.state
            assertFalse(restored.companionInstalled)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, restored.companionSetupIntent)
            assertEquals(DockOpenMode.OFF, restored.dockOpenMode)
            assertFalse(restored.toDevicePolicy().dockAssistant)
            assertState(restored)
            assertHomeUnavailable()
            assertIdlePrimary()
        }
        reportPassed("tekitDockHomeRestart")
    }

    private fun requireDisposablePrimary() {
        assertTrue("Dock Home smoke requires a debug Android 9 x86_64 emulator",
            BuildConfig.DEBUG && Build.VERSION.SDK_INT == 28 && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"))
        val user = requireNotNull(InstrumentationRegistry.getArguments().getString("managedProfileUser")?.toIntOrNull())
        assertTrue(user in 1..Endpoints.MAX_USER_ID)
        assertEquals(user, currentUserId())
        assertEquals(RuntimeRole.PRIMARY, app.role)
        assertTrue(ManagementAuthority(app).primaryAllowed())
    }

    private fun assertIdlePrimary() {
        assertTrue(runtime.configLoaded)
        assertFalse(DaemonRegistry.isConnected() || DaemonRegistry.isAttaching() || runtime.daemonReady)
        assertEquals(SharedPrimaryPreferences(autoActivation = false, vpnWanted = false),
            runtime.sharedPrimaryPreferences)
        assertEquals(VpnState.Stopped, VpnController.state.value)
        assertNull(runtime.companionSession.value)
        assertEquals(PrimarySharingView.Inactive, runtime.statusSharing.view())
    }

    private fun assertState(expected: AppState) {
        val file = app.createDeviceProtectedStorageContext().filesDir.resolve(AppStateStore.FILE_NAME)
        assertEquals(expected, AppStateCodec.decode(file.readText()))
        assertEquals(expected, runtime.state)
    }

    private inline fun withSettings(verify: () -> Unit) {
        val settings = instrumentation.startActivitySync(
            Intent(app, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        ) as SettingsActivity
        try {
            awaitText(R.string.tab_device)
            verify()
        } finally {
            instrumentation.runOnMainSync { settings.finish() }
        }
    }

    private fun selectOpeningMode(label: Int) {
        awaitText(R.string.dock_open_title, scroll = Direction.UP, enabledAction = true).click()
        awaitText(label, enabledAction = true).click()
    }

    private fun assertHomeUnavailable() {
        awaitText(R.string.tab_device).click()
        awaitText(R.string.dock_open_off, scroll = Direction.UP)
        awaitText(R.string.dock_open_title, scroll = Direction.UP, enabledAction = true).click()
        awaitText(R.string.dock_open_home_needs_companion)
        val home = awaitText(R.string.dock_open_home)
        assertTrue("Home is selectable without confirmed Companion installation",
            generateSequence(home) { it.parent }.any { !it.isEnabled })
        awaitText(R.string.cancel, enabledAction = true).click()
    }

    private suspend fun confirmRemoval(daemon: RemovalDaemon): IDaemonCallback {
        val action = RemovalAction.REMOVE_COMPANION
        awaitText(action.title, scroll = Direction.DOWN, enabledAction = true).click()
        awaitText(action.warning)
        awaitText(action.confirmLabel, enabledAction = true).click()
        return daemon.nextRemoval()
    }

    private fun awaitText(label: Int, scroll: Direction? = null, enabledAction: Boolean = false): UiObject2 =
        awaitText(app.getString(label), scroll, enabledAction)

    private fun awaitText(
        title: String,
        scroll: Direction? = null,
        enabledAction: Boolean = false,
        contains: Boolean = false,
    ): UiObject2 {
        val packageSelector = By.pkg(app.packageName)
        val selector = if (contains) packageSelector.textContains(title) else packageSelector.text(title)
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        do {
            try {
                val items = device.findObjects(selector)
                if (items.isEmpty() && scroll != null) {
                    device.findObject(By.pkg(app.packageName).scrollable(true))?.scroll(scroll, 0.5f)
                }
                for (item in items) {
                    if (!enabledAction) return item
                    generateSequence(item) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
                        ?.let { return it }
                }
                SystemClock.sleep(100)
            } catch (_: StaleObjectException) {
                // Compose can replace an accessibility node while scrolling or switching panes.
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        val labels = device.findObjects(By.pkg(app.packageName)).mapNotNull { it.text }.take(30)
        throw AssertionError("Settings did not show ${if (enabledAction) "an enabled " else ""}$title. Visible: $labels")
    }

    private fun reportPassed(marker: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString(marker, "passed") })
    }

    private class RemovalDaemon : SmokeDaemon() {
        private val removals = Channel<IDaemonCallback>(Channel.UNLIMITED)
        val policy = MutableStateFlow<DevicePolicy?>(null)

        override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
            when (method) {
                Methods.SystemPolicy.name -> {
                    val submitted = Methods.SystemPolicy.decodeParams(Json.parseToJsonElement(paramsJson))
                    reply(callback, Methods.SystemPolicy, Unit)
                    policy.value = submitted
                }
                Methods.CompanionRemove.name -> check(removals.trySend(callback).isSuccess)
                else -> super.call(method, paramsJson, callback)
            }
        }

        suspend fun awaitPolicy(expected: DevicePolicy) {
            withTimeout(WAIT_MS) { policy.first { it == expected } }
        }

        suspend fun nextRemoval(): IDaemonCallback = withTimeout(WAIT_MS) { removals.receive() }
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val UNCERTAIN_REMOVAL = "Smoke fixture could not confirm Companion absence"
    }
}
