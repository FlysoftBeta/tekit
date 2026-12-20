package app.tekit.sharing

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.UriPermission
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.MainUserVpnActivity
import app.tekit.ManagedProfilePointer
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Methods
import app.tekit.protocol.encodeJson
import app.tekit.sharing.testfixture.StatusSharingPreferenceReceiver
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnProcessMode
import app.tekit.vpn.VpnState
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description

class CrossProfileStatusSharingInstrumentedTest {
    private val vpnSmokeEnabled = InstrumentationRegistry.getArguments().getString("vpnSmoke") == "true"
    private val profileAvailabilitySmokeEnabled =
        InstrumentationRegistry.getArguments().getString("profileAvailabilitySmoke") == "true"

    @get:Rule
    val timeout: Timeout = Timeout.seconds(150)

    @get:Rule
    val uiOnFailure: TestWatcher = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            if (vpnSmokeEnabled) return
            val visible = runCatching {
                val labels = listOf(
                    R.string.maintenance_diagnostics,
                    R.string.status_title,
                    R.string.management_reinstall_title,
                    R.string.management_reinstall_primary,
                    R.string.activation_title,
                    R.string.vpn_connection,
                    R.string.connect_companion_action,
                    R.string.permissions_title,
                    R.string.vpn_main_title,
                    R.string.status_sharing_title,
                    R.string.status_sharing_outgoing,
                    R.string.status_sharing_receive,
                    R.string.status_sharing_incoming,
                    R.string.status_sharing_unpaired,
                    R.string.status_sharing_pair_instructions,
                    R.string.status_sharing_unavailable,
                ).associateBy(app::getString)
                device.findObjects(By.pkg(app.packageName)).asSequence()
                    .mapNotNull { it.text?.let(labels::get) }
                    .distinct()
                    .joinToString(" | ", transform = app.resources::getResourceEntryName)
            }.getOrElse { "unavailable (${it.javaClass.simpleName})" }
            error.addSuppressed(AssertionError("Visible Tekit navigation labels: ${visible.ifBlank { "none" }}"))
        }
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val resolver get() = app.contentResolver
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    @Test
    fun oneCompanionConnectionSharesPreferencesAndVpnUntilEitherSideDisconnects() {
        val profileArgument = InstrumentationRegistry.getArguments().getString("managedProfileUser")
        assumeNotNull(profileArgument)
        val profileUser = checkNotNull(profileArgument).toInt()
        assertEquals(Endpoints.USER_ID, currentUserId())
        val application = app.applicationContext as TekitApplication
        assertEquals(RuntimeRole.COMPANION, application.role)
        val companion = checkNotNull(application.companionRuntime)
        assertEquals(VpnProcessMode.FORWARDER, VpnProcessMode.current)
        assertTrue(profileUser in 1..Endpoints.MAX_USER_ID)
        val profile = UserHandle.getUserHandleForUid(profileUser * Endpoints.USER_ID_RANGE)
        assertTrue(profile in checkNotNull(app.getSystemService(UserManager::class.java)).userProfiles)
        assertFalse(vpnSmokeEnabled && profileAvailabilitySmokeEnabled)
        val profileSmoke = if (profileAvailabilitySmokeEnabled || vpnSmokeEnabled) {
            assertIsolatedProfileSmoke(profileUser, profile)
            VpnPolicySmoke(app, profileUser, ::shell)
        } else {
            null
        }

        openCompanionStatusSharing(connected = false)
        assertStatusSharingCleared(profileUser)
        assertVpnDisconnected()
        profileSmoke?.disableBeforeConnecting()

        val initialPreferences = SharedPrimaryPreferences(true, false)
        val firstPermission = connectCompanion(profileUser, initialPreferences)
        val firstUri = qualifiedStatusUri(firstPermission.uri, profileUser)
        val firstBridge = assertProviderPreferences(firstUri, initialPreferences)
        assertBridgePreferences(firstBridge, initialPreferences)
        openCompanionStatusSharing(connected = true)
        assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_on)
        assertShownPreference(R.string.status_sharing_vpn_switch, R.string.status_sharing_preference_off)

        if (vpnSmokeEnabled) {
            launchPrimarySettings(profileUser)
            openStatusFromPrimarySettings()
            findText(R.string.activation_auto_offline)
        }
        awaitStatusPreferenceNotification(profileUser, firstUri) {
            if (vpnSmokeEnabled) {
                clickPageLink(R.string.activation_auto)
            } else {
                saveAutoActivationOff(profileUser)
            }
        }
        val savedPreferences = SharedPrimaryPreferences(false, false)
        awaitStoppedWithPreferences(savedPreferences)
        if (vpnSmokeEnabled) openCompanionStatusSharing(connected = true)
        assertTrue("Companion did not refresh the visible preferences", device.wait(
            Until.gone(exactText(R.string.status_sharing_preference_on)),
            UI_TIMEOUT_MS,
        ) == true)
        assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_off)
        assertShownPreference(R.string.status_sharing_vpn_switch, R.string.status_sharing_preference_off)
        assertStatusReadGrantUnchanged(profileUser, firstPermission)
        assertBridgePreferences(firstBridge, savedPreferences)
        assertProviderPreferences(firstUri, savedPreferences)
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitStatusNotification", "passed") })

        var activeBridge = if (profileAvailabilitySmokeEnabled) {
            val restartedBridge = verifyStatusSharingAcrossProfileRestart(
                profileUser, profile, firstPermission, firstUri, firstBridge, vpnWanted = false,
                whileStopped = { assertVpnDisconnected() },
                afterUnlock = { awaitStoppedWithPreferences(savedPreferences) },
            )
            verifyStatusSharingAcrossProfilePointerChange(profileUser, firstPermission, firstUri, restartedBridge)
            instrumentation.sendStatus(2, Bundle().apply {
                putString("tekitProfileAvailabilitySmoke", "passed")
                putString("tekitPrimaryPointer", "passed")
            })
            openCompanionStatusSharing(connected = true)
            restartedBridge
        } else {
            firstBridge
        }

        val vpnSmoke = profileSmoke.takeIf { vpnSmokeEnabled }
        vpnSmoke?.verify(whileRunning = {
            withTemporaryProfilePointer(null) {
                assertBridgeDenied(activeBridge)
                awaitProfileUnavailable("without a profile pointer")
                assertStatusReadGrantUnchanged(profileUser, firstPermission)
            }
            awaitProfilePointerRecovery()
            assertStatusReadGrantUnchanged(profileUser, firstPermission)

            activeBridge = verifyStatusSharingAcrossProfileRestart(
                profileUser, profile, firstPermission, firstUri, activeBridge, vpnWanted = true,
                whileStopped = { awaitProfileUnavailable("while the profile is stopped") },
                afterUnlock = { awaitProfileRestartRecovery() },
            )
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitLiveProfileRestart", "passed") })
        }) { wanted ->
            val value = if (wanted) R.string.status_sharing_preference_on else R.string.status_sharing_preference_off
            assertShownPreference(R.string.status_sharing_vpn_switch, value)
            assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_off)
            val expected = SharedPrimaryPreferences(autoActivation = false, vpnWanted = wanted)
            assertBridgePreferences(activeBridge, expected)
            assertProviderPreferences(firstUri, expected)
            assertEquals(expected, livePrimaryPreferences.value)
            assertStatusReadGrantUnchanged(profileUser, firstPermission)
        }
        click(R.string.status_sharing_revoke)
        assertStatusSharingCleared(profileUser, firstUri)
        assertBridgeDenied(activeBridge)
        assertVpnDisconnected()

        val secondPermission = connectCompanion(profileUser, savedPreferences)
        val secondUri = qualifiedStatusUri(secondPermission.uri, profileUser)
        assertNotEquals(firstUri, secondUri)
        val secondBridge = assertProviderPreferences(secondUri, savedPreferences)
        assertNotEquals(activeBridge.asBinder(), secondBridge.asBinder())
        assertBridgePreferences(secondBridge, savedPreferences)
        assertStatusReadDenied(firstUri)
        assertBridgeDenied(activeBridge)

        if (vpnSmoke != null) {
            vpnSmoke.verify()
            assertStatusReadGrantUnchanged(profileUser, secondPermission)
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitVpnSmoke", "passed") })
        }

        openPrimaryStatusSharing(profileUser)
        findText(R.string.status_sharing_shared)
        assertFalse("Dock forwarding smoke requires an idle Daemon registry",
            DaemonRegistry.isConnected() || DaemonRegistry.isAttaching())
        val daemon = RecordingDockDaemon()
        val expectedDockCalls = listOf("dock.open")
        try {
            DaemonRegistry.attach(daemon)
            assertSame(daemon, DaemonRegistry.daemon())
            assertEquals(secondBridge.asBinder(), primaryPreferenceSync.liveConnection()?.binder)
            runBlocking { withTimeout(UI_TIMEOUT_MS) { companion.openPrimaryDock() } }
            assertEquals(expectedDockCalls, daemon.calls.toList())

            click(R.string.status_sharing_revoke)
            findText(R.string.status_sharing_unpaired)
            openCompanionStatusSharing(connected = false)
            assertStatusSharingCleared(profileUser, firstUri, secondUri)
            assertBridgeDenied(secondBridge)
            assertVpnDisconnected()

            assertNull(primaryPreferenceSync.liveConnection())
            assertSame(daemon, DaemonRegistry.daemon())
            runBlocking { withTimeout(UI_TIMEOUT_MS) { companion.openPrimaryDock() } }
            assertEquals(expectedDockCalls, daemon.calls.toList())
        } finally {
            daemon.close()
        }
        assertFalse(DaemonRegistry.isConnected())
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitDockForwarding", "passed") })

        if (profileAvailabilitySmokeEnabled || vpnSmokeEnabled) {
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitVpnPointer", "passed") })
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("tekitStatusReader", "passed")
            putString("tekitConnectCompanion", "passed")
        })
    }

    private fun launchPrimarySettings(profileUser: Int) {
        val component = ComponentName(app, SettingsActivity::class.java).flattenToShortString()
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        val output = shell("am start -W --user $profileUser -f $flags -n $component")
        assertTrue(output, !output.contains("Error:") && !output.contains("Status: timeout"))
    }

    private fun openPrimaryStatusSharing(profileUser: Int) {
        launchPrimarySettings(profileUser)
        openStatusSharingFromPrimarySettings()
    }

    private fun openStatusSharingFromPrimarySettings() {
        openStatusFromPrimarySettings()
        clickPageLink(R.string.status_sharing_outgoing)
    }

    private fun openStatusFromPrimarySettings() {
        click(R.string.tab_maintenance)
        findText(R.string.maintenance_diagnostics)
        clickPageLink(R.string.status_title)
        findText(R.string.activation_title)
    }

    private fun openCompanionStatusSharing(connected: Boolean) {
        app.startActivity(Intent(app, MainUserVpnActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
        findText(R.string.vpn_main_title)
        findText(if (connected) R.string.companion_connection_connected else R.string.companion_connection_disconnected)
        findText(if (connected) R.string.vpn_intent_off else R.string.vpn_intent_unknown)
        clickPageLink(R.string.status_sharing_receive)
    }

    private fun singleStatusReadGrant(profileUser: Int): UriPermission = statusGrants(profileUser).single().also {
        assertTrue(it.isReadPermission)
        assertFalse(it.isWritePermission)
    }

    private fun assertStatusReadGrantUnchanged(profileUser: Int, original: UriPermission) {
        val current = singleStatusReadGrant(profileUser)
        assertEquals(original.uri, current.uri)
        assertEquals(original.persistedTime, current.persistedTime)
    }

    private fun qualifiedStatusUri(uri: Uri, profileUser: Int): Uri =
        uri.buildUpon().encodedAuthority("$profileUser@${app.packageName}.status-sharing").build()

    private fun assertStatusSharingCleared(profileUser: Int, vararg revokedUris: Uri) {
        findText(R.string.status_sharing_pair_instructions)
        assertPreferencesHidden()
        assertTrue(statusGrants(profileUser).isEmpty())
        revokedUris.forEach(::assertStatusReadDenied)
    }

    private fun assertPreferencesHidden() {
        assertFalse(device.hasObject(exactText(R.string.status_sharing_auto_activation)))
        assertFalse(device.hasObject(exactText(R.string.status_sharing_vpn_switch)))
    }

    private fun assertIsolatedProfileSmoke(profileUser: Int, profile: UserHandle) {
        val users = checkNotNull(app.getSystemService(UserManager::class.java))
        val mainUser = UserHandle.getUserHandleForUid(0)
        assertTrue("Profile smoke requires an Android 9 x86_64 emulator", Build.VERSION.SDK_INT == 28 &&
            Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" && shell("getprop ro.kernel.qemu").trim() == "1")
        assertEquals("Main User must be in the foreground", "0", shell("am get-current-user").trim())
        assertEquals(profileUser, ManagedProfilePointer.read(app))
        assertEquals(setOf(mainUser, profile), users.userProfiles.toSet())
        val listedUsers = shell("pm list users").trim().lineSequence().map(String::trim).toList()
        assertEquals("Users:", listedUsers.firstOrNull())
        assertEquals("Only the Main User and the test profile may be present", setOf(0, profileUser),
            listedUsers.drop(1).map { USER_LIST_ENTRY.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.toSet())
        assertEquals("The test app requires its existing WRITE_SECURE_SETTINGS permission to write the profile pointer",
            PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS))
    }

    private fun verifyStatusSharingAcrossProfileRestart(
        profileUser: Int,
        profile: UserHandle,
        permission: UriPermission,
        uri: Uri,
        bridge: IPrimaryBridge,
        vpnWanted: Boolean,
        whileStopped: () -> Unit = {},
        afterUnlock: () -> Unit = {},
    ): IPrimaryBridge {
        val vpnPreference = if (vpnWanted) {
            R.string.status_sharing_preference_on
        } else {
            R.string.status_sharing_preference_off
        }
        val expected = SharedPrimaryPreferences(autoActivation = false, vpnWanted = vpnWanted)
        assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_off)
        assertShownPreference(R.string.status_sharing_vpn_switch, vpnPreference)

        withStoppedProfile(profileUser, profile) {
            findText(R.string.status_sharing_unavailable)
            assertPreferencesHidden()
            assertStatusReadGrantUnchanged(profileUser, permission)
            assertThrows(RemoteException::class.java) { bridge.readPreferences() }
            whileStopped()
        }

        afterUnlock()
        assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_off)
        assertShownPreference(R.string.status_sharing_vpn_switch, vpnPreference)
        assertStatusReadGrantUnchanged(profileUser, permission)
        val restoredBridge = assertProviderPreferences(uri, expected)
        assertNotEquals(bridge.asBinder(), restoredBridge.asBinder())
        assertBridgePreferences(restoredBridge, expected)
        assertEquals(expected, livePrimaryPreferences.value)
        return restoredBridge
    }

    private fun withStoppedProfile(profileUser: Int, profile: UserHandle, verify: () -> Unit) {
        val users = checkNotNull(app.getSystemService(UserManager::class.java))
        assertTrue("The test profile must be unlocked before stopping it", users.isUserUnlocked(profile))

        var failure: Throwable? = null
        try {
            // Main User remains active while the selected profile stops.
            val stopped = shell("am stop-user -w -f $profileUser")
            assertFalse(stopped, stopped.contains("Error:"))
            assertFalse("The stopped profile must be locked", users.isUserUnlocked(profile))
            verify()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                val started = shell("am start-user $profileUser")
                assertFalse(started, started.contains("Error:"))
                val deadline = SystemClock.elapsedRealtime() + UI_TIMEOUT_MS
                while (!users.isUserUnlocked(profile) && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(100)
                }
                assertTrue("The restarted profile did not unlock", users.isUserUnlocked(profile))
            } catch (cleanupFailure: Throwable) {
                if (failure == null) throw cleanupFailure
                failure.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun verifyStatusSharingAcrossProfilePointerChange(
        profileUser: Int,
        permission: UriPermission,
        uri: Uri,
        bridge: IPrimaryBridge,
    ) {
        val missingProfile = unusedProfileId(profileUser)
        withTemporaryProfilePointer(missingProfile) {
            assertBridgeDenied(bridge)
            assertStatusReadDenied(uri)
            assertVpnDisconnected()
            findText(R.string.status_sharing_unavailable)
            assertPreferencesHidden()
            val revokeLabel = findText(R.string.status_sharing_revoke)
            val revokeAction = generateSequence(revokeLabel) { it.parent }.firstOrNull { it.isClickable }
            assertTrue("Companion must be able to disconnect while Primary is unavailable", revokeAction?.isEnabled == true)
            assertStatusReadGrantUnchanged(profileUser, permission)
        }

        assertEquals(profileUser, ManagedProfilePointer.read(app))
        assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_off)
        assertShownPreference(R.string.status_sharing_vpn_switch, R.string.status_sharing_preference_off)
        assertRetainedStatusSharing(profileUser, permission, uri, bridge)

        launchPrimarySettings(profileUser)
        assertPrimarySettingsVisible()
        val primaryPid = primaryProcessId(profileUser)
        withTemporaryProfilePointer(missingProfile) {
            assertPrimaryReinstallStatus()
            assertEquals("The open Settings screen must check access in its existing process",
                primaryPid, primaryProcessId(profileUser))
            assertBridgeDenied(bridge)
            assertStatusReadDenied(uri)
            assertStatusReadGrantUnchanged(profileUser, permission)
            assertVpnDisconnected()

            assertTrue(device.pressBack())
            assertTrue("The active Settings denial must be dismissed before launching a new Settings screen",
                device.wait(Until.gone(exactText(R.string.management_reinstall_title)), UI_TIMEOUT_MS) == true)
            launchPrimarySettings(profileUser)
            assertPrimaryReinstallStatus()
            assertEquals("The Primary must check access in its existing process", primaryPid, primaryProcessId(profileUser))
        }

        assertEquals(profileUser, ManagedProfilePointer.read(app))
        launchPrimarySettings(profileUser)
        assertPrimarySettingsVisible()
        assertRetainedStatusSharing(profileUser, permission, uri, bridge)

        openStatusSharingFromPrimarySettings()
        findText(R.string.status_sharing_shared)
        findText(R.string.status_sharing_revoke)
        withTemporaryProfilePointer(missingProfile) {
            assertPrimaryReinstallStatus()
            assertBridgeDenied(bridge)
            assertStatusReadDenied(uri)
            assertStatusReadGrantUnchanged(profileUser, permission)
            assertVpnDisconnected()
        }

        assertEquals(profileUser, ManagedProfilePointer.read(app))
        openPrimaryStatusSharing(profileUser)
        findText(R.string.status_sharing_shared)
        assertRetainedStatusSharing(profileUser, permission, uri, bridge)
    }

    private fun assertPrimaryReinstallStatus() {
        findText(R.string.status_title)
        findText(R.string.management_reinstall_title)
        findText(R.string.management_reinstall_primary)
        val productControls = listOf(
            R.string.tab_overview, R.string.tab_apps, R.string.tab_network,
            R.string.tab_device, R.string.tab_maintenance, R.string.activation_title,
            R.string.status_sharing_outgoing, R.string.status_sharing_shared,
            R.string.connect_companion_action, R.string.status_sharing_revoke,
        )
        for (label in productControls) {
            assertFalse("Read-only Primary status exposed ${app.getString(label)}", device.hasObject(exactText(label)))
        }
    }

    private fun assertPrimarySettingsVisible() {
        assertTrue("Primary did not show its Settings navigation",
            device.wait(Until.hasObject(exactText(R.string.tab_maintenance)), UI_TIMEOUT_MS) == true)
        assertFalse(device.hasObject(exactText(R.string.management_reinstall_title)))
    }

    private fun primaryProcessId(profileUser: Int): Int {
        val separator = Regex("\\s+")
        val pid = shell("ps -A -o UID:10,PID,NAME").lineSequence().mapNotNull { line ->
            val columns = line.trim().split(separator, limit = 3)
            val userId = columns[0].toIntOrNull()?.div(Endpoints.USER_ID_RANGE)
            if (userId == profileUser && columns.getOrNull(2) == app.packageName) columns[1].toIntOrNull() else null
        }.singleOrNull()
        return checkNotNull(pid) { "Could not identify the main Primary process" }
    }

    private fun unusedProfileId(profileUser: Int): Int =
        if (profileUser < Endpoints.MAX_USER_ID) profileUser + 1 else profileUser - 1

    private fun withTemporaryProfilePointer(profileUser: Int?, verify: () -> Unit) {
        val original = checkNotNull(Settings.Global.getString(resolver, Endpoints.MANAGED_PROFILE_USER_KEY))
        var failure: Throwable? = null
        try {
            writeProfilePointer(profileUser?.toString())
            assertEquals(profileUser, ManagedProfilePointer.read(app))
            verify()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                writeProfilePointer(original)
            } catch (cleanupFailure: Throwable) {
                if (failure == null) throw cleanupFailure
                failure.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun assertRetainedStatusSharing(
        profileUser: Int,
        permission: UriPermission,
        uri: Uri,
        bridge: IPrimaryBridge,
    ) {
        assertStatusReadGrantUnchanged(profileUser, permission)
        val expected = SharedPrimaryPreferences(false, false)
        awaitStoppedWithPreferences(expected)
        assertBridgePreferences(bridge, expected)
        assertProviderPreferences(uri, expected)
    }

    private fun writeProfilePointer(value: String?) {
        val key = Endpoints.MANAGED_PROFILE_USER_KEY
        val written = try {
            Settings.Global.putString(resolver, key, value)
        } catch (denied: SecurityException) {
            throw AssertionError("The test app cannot write the managed profile pointer through Settings.Global", denied)
        }
        assertTrue("Settings.Global rejected the managed profile pointer write", written)
        assertEquals(value, Settings.Global.getString(resolver, key))
    }

    private fun assertStatusReadDenied(uri: Uri) {
        assertThrows(SecurityException::class.java) { resolver.query(uri, null, null, null, null)?.close() }
    }

    private fun assertBridgeDenied(bridge: IPrimaryBridge) {
        assertThrows(SecurityException::class.java) { bridge.readPreferences() }
        assertThrows(SecurityException::class.java) { bridge.sync(UUID.randomUUID().toString(), Binder()) }
    }

    private fun assertBridgePreferences(bridge: IPrimaryBridge, expected: SharedPrimaryPreferences) {
        assertArrayEquals(
            longArrayOf(if (expected.autoActivation) 1L else 0L, if (expected.vpnWanted) 1L else 0L),
            bridge.readPreferences(),
        )
    }

    private fun assertProviderPreferences(uri: Uri, expected: SharedPrimaryPreferences): IPrimaryBridge =
        checkNotNull(resolver.query(uri, null, null, null, null)).use { cursor ->
            assertArrayEquals(STATUS_COLUMNS, cursor.columnNames)
            assertEquals(1, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals(expected, decodeStatusValues(cursor.getLong(0), cursor.getLong(1)))
            val binder = checkNotNull(cursor.extras.getBinder(STATUS_READER)) { "Provider did not return the Primary bridge" }
            assertEquals(IPrimaryBridge.DESCRIPTOR, binder.interfaceDescriptor)
            val connection = primaryPreferenceSync.liveConnection()
            assertEquals(binder, connection?.binder)
            assertEquals(uri.toString(), connection?.uri)
            checkNotNull(IPrimaryBridge.Stub.asInterface(binder))
        }

    private fun assertShownPreference(label: Int, value: Int) {
        val labelSelector = exactText(label)
        val valueSelector = exactText(value)
        val deadline = SystemClock.elapsedRealtime() + UI_TIMEOUT_MS
        do {
            try {
                val bounds = device.findObject(labelSelector)?.visibleBounds
                if (bounds != null && device.findObjects(valueSelector).any {
                        it.visibleBounds.centerY() in bounds.top until bounds.bottom
                    }) return
            } catch (_: StaleObjectException) {
                // A refresh replaced the row. Read both nodes again from the current layout.
            }
            Thread.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Tekit did not show ${app.getString(value)} for ${app.getString(label)}")
    }

    private fun saveAutoActivationOff(profileUser: Int) {
        val component = ComponentName(app, StatusSharingPreferenceReceiver::class.java).flattenToShortString()
        val action = StatusSharingPreferenceReceiver.SAVE_AUTO_ACTIVATION_OFF
        val output = shell("am broadcast --user $profileUser -a $action -n $component")
        assertTrue(output, output.lineSequence().any { it.trim() == "Broadcast completed: result=${Activity.RESULT_OK}" })
    }

    private fun awaitStatusPreferenceNotification(profileUser: Int, grantUri: Uri, changePreference: () -> Unit) {
        val notification = CompletableDeferred<Uri?>()
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                notification.complete(uri)
            }
        }
        val parent = Uri.parse("content://${app.packageName}.status-sharing$PATH_PREFIX$profileUser")
        resolver.registerContentObserver(grantUri, false, observer)
        try {
            changePreference()
            val changedUri = checkNotNull(runBlocking { withTimeoutOrNull(UI_TIMEOUT_MS) { notification.await() } }) {
                "Companion did not receive a URI notification for Primary's saved preference change"
            }
            assertTrue("Expected the token-free Primary preferences URI in the notification",
                changedUri == parent || changedUri == qualifiedStatusUri(parent, profileUser))
        } finally {
            resolver.unregisterContentObserver(observer)
        }
    }

    private fun connectCompanion(profileUser: Int, expected: SharedPrimaryPreferences): UriPermission {
        val existingUris = resolver.persistedUriPermissions.map { it.uri }.toSet()
        assertTrue(statusGrants(profileUser).isEmpty())
        assertVpnDisconnected()
        launchPrimarySettings(profileUser)
        click(R.string.tab_network)
        findText(R.string.vpn_work_title)
        clickPageLink(R.string.connect_companion_action)
        awaitStoppedWithPreferences(expected)
        findText(R.string.companion_connection_connected)
        findText(R.string.tab_network)
        assertTrue(device.wait(Until.gone(exactText(R.string.connect_companion_action)), UI_TIMEOUT_MS) == true)
        return singleStatusReadGrant(profileUser).also { grant ->
            assertEquals(existingUris + grant.uri, resolver.persistedUriPermissions.map { it.uri }.toSet())
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun assertVpnDisconnected() = awaitStoppedWithPreferences(null)

    private fun awaitStoppedWithPreferences(expected: SharedPrimaryPreferences?) {
        val reached = runBlocking {
            withTimeoutOrNull(UI_TIMEOUT_MS) {
                combine(livePrimaryPreferences, VpnController.state) { preferences, service ->
                    preferences == expected && service == VpnState.Stopped
                }.first { it }
            }
        }
        assertTrue(
            "Companion expected preferences=$expected and a stopped VPN service. " +
                "preferences=${livePrimaryPreferences.value} and service=${VpnController.state.value}.",
            reached == true,
        )
    }

    private fun statusGrants(profileUser: Int) = resolver.persistedUriPermissions.filter {
        it.uri.authority?.substringAfter('@') == "${app.packageName}.status-sharing" &&
            parseStatusGrantPath(it.uri.encodedPath.orEmpty())?.userId == profileUser
    }

    private fun findText(label: Int) = checkNotNull(device.wait(
        Until.findObject(By.pkg(app.packageName).textContains(app.getString(label))), UI_TIMEOUT_MS,
    )) { "Tekit did not show ${app.getString(label)}" }

    private fun clickPageLink(label: Int) {
        val link = exactText(label)
        val page = By.pkg(app.packageName).scrollable(true)
        val deadline = SystemClock.elapsedRealtime() + UI_TIMEOUT_MS
        do {
            try {
                val target = device.wait(Until.findObject(link), 200L)
                if (target != null) {
                    target.click()
                    return
                }
                device.findObject(page)?.scroll(Direction.DOWN, 0.7f)
            } catch (_: StaleObjectException) {
                // Scrolling can replace Compose accessibility nodes. Resolve them again on the next pass.
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Tekit did not offer ${app.getString(label)}")
    }

    private fun click(label: Int) {
        checkNotNull(device.wait(Until.findObject(exactText(label)), UI_TIMEOUT_MS)) {
            "Tekit did not offer ${app.getString(label)}"
        }.click()
    }

    private fun exactText(label: Int) = By.pkg(app.packageName).text(app.getString(label))

    private companion object {
        val USER_LIST_ENTRY = Regex("""UserInfo\{(\d+):[^{}]+:[\da-fA-F]+\}(?: running)?""")
        const val UI_TIMEOUT_MS = 10_000L
    }
}

/** Records local RPCs and releases the registry attachment through its Binder death recipient. */
private class RecordingDockDaemon : IDaemonService.Default(), AutoCloseable {
    val calls = CopyOnWriteArrayList<String>()
    private val recipients = mutableSetOf<IBinder.DeathRecipient>()
    private val binder = object : Binder() {
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            synchronized(recipients) { recipients.add(recipient) }
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            synchronized(recipients) { recipients.remove(recipient) }
    }

    override fun asBinder(): IBinder = binder

    override fun call(method: String, paramsJson: String, callback: IDaemonCallback) {
        calls += method
        assertEquals(Methods.DockOpen.name, method)
        assertEquals(encodeJson(Methods.DockOpen.params, Unit).toString(), paramsJson)
        callback.onFrame(FrameCodec.encode(Frame.Response(0, encodeJson(Methods.DockOpen.result, Unit))))
    }

    override fun close() {
        val linked = synchronized(recipients) { recipients.toList().also { recipients.clear() } }
        linked.forEach { it.binderDied() }
    }
}
