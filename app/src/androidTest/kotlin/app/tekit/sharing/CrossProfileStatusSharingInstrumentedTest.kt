package app.tekit.sharing

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.UriPermission
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.tekit.DockActivity
import app.tekit.EngineerModeActivationService
import app.tekit.MainActivity
import app.tekit.MainUserVpnActivity
import app.tekit.ManagedProfilePointer
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.SettingsActivity
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.protocol.Endpoints
import app.tekit.sharing.testfixture.StatusSharingPreferenceReceiver
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnProcessMode
import app.tekit.vpn.VpnState
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description

class CrossProfileStatusSharingInstrumentedTest {
    private val vpnSmokeEnabled = InstrumentationRegistry.getArguments().getString("vpnSmoke") == "true"
    private val hostVpnSmokeEnabled = vpnSmokeEnabled &&
        InstrumentationRegistry.getArguments().getString("hostInstall") == "true"
    private val profileAvailabilitySmokeEnabled =
        InstrumentationRegistry.getArguments().getString("profileAvailabilitySmoke") == "true"
    private val companionRestartEnabled = InstrumentationRegistry.getArguments().getString("companionRestart") == "true"

    @get:Rule
    val timeout: Timeout = Timeout.seconds(if (vpnSmokeEnabled) 240 else 150)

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
                    R.string.companion_installation_confirmed,
                    R.string.companion_installation_unconfirmed,
                    R.string.companion_install_action,
                    R.string.companion_reinstall_action,
                    R.string.permissions_title,
                    R.string.permission_accessibility,
                    R.string.permission_accessibility_repair,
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
    private val companionRuntime get() = checkNotNull((app.applicationContext as TekitApplication).companionRuntime)
    private val resolver get() = app.contentResolver
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    @Test
    fun daemonRecoversOwnerlessMainUserVpnPolicy() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("daemonVpnRecovery") == "true")
        val profileUser = checkNotNull(arguments.getString("managedProfileUser")?.toIntOrNull())
        assertTrue(profileUser in 1..Endpoints.MAX_USER_ID)
        assertEquals(Endpoints.USER_ID, currentUserId())
        assertOwnerlessCompanion(app)
        val profile = UserHandle.getUserHandleForUid(profileUser * Endpoints.USER_ID_RANGE)
        assertIsolatedProfileSmoke(profileUser, profile)

        runBlocking { withTimeout(UI_TIMEOUT_MS) { DaemonRegistry.attachments.first { it != null } } }
        assertVpnDisconnected()
        openPrimaryNetwork(profileUser)
        val preferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        val grant = connectCompanion(profileUser, preferences)
        val connection = checkNotNull(companionRuntime.liveConnection())
        VpnPolicySmoke(app, companionRuntime, profileUser, ::shell).verifyDaemonPolicyRecovery()
        assertStatusReadGrantUnchanged(profileUser, grant)
        assertSame(connection, companionRuntime.liveConnection())
        assertEquals(preferences, companionRuntime.livePrimaryPreferences.value)
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitDaemonVpnRecovery", "passed") })
    }

    @Test
    fun oneCompanionConnectionSharesPreferencesAndVpnUntilEitherSideDisconnects() {
        val profileArgument = InstrumentationRegistry.getArguments().getString("managedProfileUser")
        require(!companionRestartEnabled || (vpnSmokeEnabled && profileArgument != null)) {
            "Companion restart verification requires VPN smoke and a managedProfileUser argument"
        }
        assumeNotNull(profileArgument)
        val profileUser = checkNotNull(profileArgument).toInt()
        assertEquals(Endpoints.USER_ID, currentUserId())
        assertOwnerlessCompanion(app)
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
            VpnPolicySmoke(app, companion, profileUser, ::shell)
        } else {
            null
        }
        val savedPreferences = SharedPrimaryPreferences(autoActivation = false, vpnWanted = false)
        if (companionRestartEnabled) {
            verifyCompanionRestart(profileUser, checkNotNull(profileSmoke), savedPreferences)
            return
        }

        startLauncher()
        assertStatusSharingCleared(profileUser)
        resumedActivity(Endpoints.USER_ID, CompanionConnectionActivity::class.java)
        assertNull(companion.liveConnection())
        assertVpnDisconnected()

        openCompanionStatusSharing(connected = false)
        assertStatusSharingCleared(profileUser)
        assertVpnDisconnected()
        profileSmoke?.disableBeforeConnecting()
        if (vpnSmokeEnabled) {
            checkNotNull(profileSmoke).configureMainUserPolicy()
            assertVpnDisconnected()
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitMainUserVpnConsent", "passed") })
        }

        val initialPreferences = savedPreferences.copy(autoActivation = !hostVpnSmokeEnabled)
        launchPrimarySettings(profileUser)
        openStatusFromPrimarySettings()
        awaitPageText(R.string.vpn_connection)
        if (hostVpnSmokeEnabled) {
            awaitPageText(R.string.permission_accessibility)
            awaitPageText(R.string.permissions_unknown)
        }
        awaitPageText(
            R.string.status_sharing_outgoing,
            absent = if (hostVpnSmokeEnabled) listOf(R.string.permission_accessibility_repair)
            else listOf(R.string.permission_accessibility, R.string.permission_accessibility_repair),
        )
        openNetworkFromPrimaryStatus()
        assertPrimaryCompanionSetupOffered(installationConfirmed = hostVpnSmokeEnabled)
        if (hostVpnSmokeEnabled) {
            assertNull("Companion already had a live session before the Connect action", companion.liveConnection())
            assertTrue("Companion already had a status grant before the Connect action", statusGrants(profileUser).isEmpty())
            resumedActivity(profileUser, SettingsActivity::class.java)
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitHostCompanionInstall", "passed") })
        }
        val firstPermission = connectCompanion(
            profileUser,
            initialPreferences,
            verifySingleQuery = profileAvailabilitySmokeEnabled,
        )
        val firstConnection = checkNotNull(companion.liveConnection())
        val firstUri = qualifiedStatusUri(firstPermission.uri, profileUser)
        val firstBridge = assertProviderBridge(firstUri)
        assertEquals(initialPreferences, companion.livePrimaryPreferences.value)
        assertBridgePreferences(firstBridge, initialPreferences)
        if (profileAvailabilitySmokeEnabled) {
            assertSame(firstConnection, companion.liveConnection())
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitSingleHandoffQuery", "passed") })
        }
        assertArrayEquals(longArrayOf(), firstBridge.readPreferences(null))
        assertArrayEquals(longArrayOf(), firstBridge.readPreferences(UUID.randomUUID().toString()))
        openCompanionStatusSharing(connected = true)
        assertShownPreferences(initialPreferences)

        if (!hostVpnSmokeEnabled) {
            if (vpnSmokeEnabled) {
                launchPrimarySettings(profileUser)
                openStatusFromPrimarySettings()
                findText(R.string.activation_auto_summary)
                assertPreferencesHidden()
                clickPageLink(R.string.activation_auto)
            } else {
                assertSaveDuringSync(firstBridge, profileUser)
            }
            awaitStoppedWithPreferences(savedPreferences)
            assertSame(firstConnection, companion.liveConnection())
            assertStatusReadGrantUnchanged(profileUser, firstPermission)
            assertBridgePreferences(firstBridge, savedPreferences)
            if (vpnSmokeEnabled) {
                assertPreferencesHidden()
                openCompanionStatusSharing(connected = true)
            }
            assertTrue("Companion did not refresh the visible preferences", device.wait(
                Until.gone(exactText(R.string.status_sharing_preference_on)),
                UI_TIMEOUT_MS,
            ) == true)
            assertShownPreferences(savedPreferences)
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitLivePreferenceSync", "passed") })
        }

        var activeBridge = if (profileAvailabilitySmokeEnabled) {
            verifyLiveAccessibilityBinding(profileUser)
            openCompanionStatusSharing(connected = true)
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
            val nonceBeforePointerClear = checkNotNull(companion.liveConnection()).nonce
            val primaryPid = primaryProcessId(profileUser)
            assertPrimaryCoreRunning("before clearing the profile pointer")
            withTemporaryProfilePointer(null) {
                assertBridgeDenied(activeBridge, nonceBeforePointerClear)
                awaitProfileUnavailable("without a profile pointer")
                awaitPrimaryCoreStoppedWithPolicy()
                assertEquals("Primary must stop Core in its existing process", primaryPid, primaryProcessId(profileUser))
                assertStatusReadGrantUnchanged(profileUser, firstPermission)
            }
            awaitProfilePointerRecovery()
            assertPrimaryCoreRunning("after restoring the profile pointer")
            assertStatusReadGrantUnchanged(profileUser, firstPermission)
            verifyOwners("before stopping the profile")
            verifyTraffic("before stopping the profile")

            val connectionBeforeRestart = checkNotNull(companion.liveConnection())
            activeBridge = verifyStatusSharingAcrossProfileRestart(
                profileUser, profile, firstPermission, firstUri, activeBridge, vpnWanted = true,
                whileStopped = { awaitProfileUnavailable("while the profile is stopped") },
                afterUnlock = { awaitProfileRestartRecovery() },
            )
            val replacement = checkNotNull(companion.liveConnection())
            assertNotSame(connectionBeforeRestart, replacement)
            assertEquals(activeBridge.asBinder(), replacement.binder)
            assertConnectionClosed(connectionBeforeRestart)
            assertFalse(
                "The old connection must not use the replacement's VPN intent",
                connectionBeforeRestart.canApplyVpnIntent(true),
            )
            connectionBeforeRestart.close()
            assertSame(replacement, companion.liveConnection())
            val runningPreferences = savedPreferences.copy(vpnWanted = true)
            assertEquals(runningPreferences, companion.livePrimaryPreferences.value)
            assertEquals(runningPreferences, replacement.readPreferences())

            verifyOwners("after restarting the profile")
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitVpnOwners", "passed") })
            verifyTraffic("after restarting the profile")
            assertSame(replacement, companion.liveConnection())
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitVpnTraffic", "passed") })
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitLiveProfileRestart", "passed") })
        }) { wanted ->
            val expected = savedPreferences.copy(vpnWanted = wanted)
            assertShownPreferences(expected)
            assertBridgePreferences(activeBridge, expected)
            assertProviderBridge(firstUri)
            assertEquals(expected, companion.livePrimaryPreferences.value)
            assertStatusReadGrantUnchanged(profileUser, firstPermission)
            if (hostVpnSmokeEnabled && wanted) {
                assertSame(firstConnection, companion.liveConnection())
                instrumentation.sendStatus(2, Bundle().apply { putString("tekitLivePreferenceSync", "passed") })
            }
        }
        val connectionBeforeDisconnect = checkNotNull(companion.liveConnection())
        click(R.string.status_sharing_revoke)
        assertStatusSharingCleared(profileUser, firstUri)
        assertBridgeDenied(activeBridge, connectionBeforeDisconnect.nonce)
        assertVpnDisconnected()
        assertConnectionClosed(connectionBeforeDisconnect)

        openPrimaryNetwork(profileUser)
        assertPrimaryCompanionSetupOffered(installationConfirmed = true)
        if (profileSmoke != null) {
            // Restart without a grant so a live connection cannot confirm installation again.
            withStoppedProfile(profileUser, profile) {
                assertTrue(statusGrants(profileUser).isEmpty())
                assertVpnDisconnected()
            }
        }

        // Wait for Settings to load Primary's saved record before the VPN fixture reads it.
        launchPrimarySettings(profileUser)
        openStatusFromPrimarySettings()
        awaitPageText(R.string.permission_accessibility)
        awaitPageText(R.string.permissions_unknown, absent = listOf(R.string.permission_accessibility_repair))
        openNetworkFromPrimaryStatus()
        assertPrimaryCompanionSetupOffered(installationConfirmed = true)
        assertTrue(
            "The saved installation check must run without a Companion grant",
            statusGrants(profileUser).isEmpty(),
        )

        val secondPermission = if (vpnSmoke == null) {
            connectCompanion(profileUser, savedPreferences)
        } else {
            vpnSmoke.verifyDisconnectedStart(
                enable = ::enablePrimaryVpn,
                reconnect = {
                    openPrimaryNetwork(profileUser)
                    assertPrimaryCompanionSetupOffered(installationConfirmed = true)
                    connectCompanion(profileUser, savedPreferences.copy(vpnWanted = true))
                },
            )
        }
        val secondUri = qualifiedStatusUri(secondPermission.uri, profileUser)
        assertNotEquals(firstUri, secondUri)
        val secondBridge = assertProviderBridge(secondUri)
        assertNotEquals(activeBridge.asBinder(), secondBridge.asBinder())
        assertBridgePreferences(secondBridge, savedPreferences)
        assertStatusReadDenied(firstUri)
        if (profileSmoke == null) {
            assertBridgeDenied(activeBridge, connectionBeforeDisconnect.nonce)
        } else {
            // Revocation was checked on the live Binder before stopping the profile.
            assertThrows(DeadObjectException::class.java) {
                activeBridge.readPreferences(connectionBeforeDisconnect.nonce)
            }
            assertFalse(activeBridge.asBinder().isBinderAlive)
        }

        val dockConnection = checkNotNull(companion.liveConnection())
        assertEquals(secondBridge.asBinder(), dockConnection.binder)
        val dockNonce = dockConnection.nonce
        assertFalse("Home must be off by default", dockConnection.openDock())
        assertSame("A declined Dock request must preserve the session", dockConnection, companion.liveConnection())
        assertEquals(savedPreferences, dockConnection.synchronizedPreferences())
        resumedActivity(profileUser, SettingsActivity::class.java)
        startLauncher()
        assertShownPreferences(savedPreferences)
        resumedActivity(Endpoints.USER_ID, CompanionConnectionActivity::class.java)

        if (hostVpnSmokeEnabled) {
            openCompanionStatusSharing(connected = true)
            assertShownPreferences(savedPreferences)
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitHostPreferences", "passed") })
        }

        if (vpnSmoke != null) {
            assertStatusReadGrantUnchanged(profileUser, secondPermission)
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitVpnSmoke", "passed") })
        }

        openPrimaryStatusSharing(profileUser)
        findText(R.string.status_sharing_shared)
        assertFalse("Dock forwarding smoke requires Daemon to be offline",
            DaemonRegistry.isConnected() || DaemonRegistry.isAttaching())
        saveTestPreference(profileUser, StatusSharingPreferenceReceiver.SELECT_DOCK_HOME)

        if (profileAvailabilitySmokeEnabled) {
            withDockAssistant { verifyForwardedDock(profileUser, useHomeGesture = true) }
        } else {
            verifyForwardedDock(profileUser, useHomeGesture = false)
        }
        assertSame(dockConnection, companion.liveConnection())
        if (profileAvailabilitySmokeEnabled) {
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitHomeGesture", "passed") })
        }

        val companionSharing = companion.statusSharing
        assertTrue(runBlocking { companionSharing.savedGrantPresence().first() })
        vpnSmoke?.startBoth()
        fun revokePrimarySharing() {
            click(R.string.status_sharing_revoke)
            findText(R.string.status_sharing_unpaired)
        }
        if (profileAvailabilitySmokeEnabled) {
            assertRevokeDuringSync(secondBridge, profileUser, ::revokePrimarySharing)
        } else {
            revokePrimarySharing()
        }
        openCompanionStatusSharing(connected = false)
        assertStatusSharingCleared(profileUser, firstUri, secondUri)
        val savedGrant = runBlocking {
            withTimeoutOrNull(UI_TIMEOUT_MS) { companionSharing.savedGrantPresence().first { !it } }
        }
        assertEquals("Companion retained the incoming URI after Primary revoked its grant", false, savedGrant)
        assertBridgeDenied(secondBridge, dockNonce)
        assertVpnDisconnected()
        if (vpnSmoke != null) {
            vpnSmoke.finishAfterGrantRevocation()
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitMainUserVpnPolicyRetained", "passed") })
        }

        assertConnectionClosed(dockConnection)
        assertNull(companion.liveConnection())
        val companionForeground = resumedActivity(Endpoints.USER_ID, CompanionConnectionActivity::class.java)
        assertThrows(SecurityException::class.java) { secondBridge.openDock(dockNonce) }
        assertDockIdle(companionForeground)

        startAssistantDock()
        assertDockIdle(companionForeground)
        assertFalse(DaemonRegistry.isConnected() || DaemonRegistry.isAttaching())
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitDockForwarding", "passed") })

        if (profileAvailabilitySmokeEnabled || vpnSmokeEnabled) {
            instrumentation.sendStatus(2, Bundle().apply {
                putString("tekitVpnPointer", "passed")
                putString("tekitCompanionInstallRecord", "passed")
            })
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("tekitStatusReader", "passed")
            putString("tekitConnectCompanion", "passed")
            if (vpnSmoke != null) putString("tekitCompanionSessionLifetime", "passed")
        })
        if (profileAvailabilitySmokeEnabled) {
            // Stage the record left when Android has released the grant and local cleanup is interrupted.
            val settings = ProfileStatusAccess(app).settings
            val pendingReleaseKey = "incoming_revoking"
            assertFalse("Companion still has a pending grant release", settings.contains(pendingReleaseKey))
            assertTrue(
                "Could not persist Companion's pending grant release",
                settings.edit().putString(pendingReleaseKey, secondUri.toString()).commit(),
            )
            assertEquals(secondUri.toString(), settings.getString(pendingReleaseKey, null))
            assertFalse("Companion still has an incoming grant record", settings.contains("incoming"))
            assertTrue("Android still holds a status grant for Companion", statusGrants(profileUser).isEmpty())
            assertNull("Companion still has a connection", companionSharing.currentConnection())
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitCompanionReleasePending", "passed") })
        }
        if (vpnSmoke != null) prepareCompanionRestart(profileUser, vpnSmoke, savedPreferences)
    }

    private fun prepareCompanionRestart(
        profileUser: Int,
        vpnSmoke: VpnPolicySmoke,
        savedPreferences: SharedPrimaryPreferences,
    ) {
        val checkpoint = companionRestartCheckpoint()
        openPrimaryNetwork(profileUser)
        val permission = connectCompanion(profileUser, savedPreferences)
        val connection = checkNotNull(companionRuntime.liveConnection())
        vpnSmoke.prepareForCompanionRestart {
            assertSame(connection, companionRuntime.liveConnection())
            assertStatusReadGrantUnchanged(profileUser, permission)
            assertTrue("Could not save the Companion restart checkpoint", checkpoint.edit()
                .putString(RESTART_URI, permission.uri.toString())
                .putLong(RESTART_PERSISTED_TIME, permission.persistedTime)
                .putString(RESTART_NONCE, connection.nonce)
                .putInt(RESTART_COMPANION_PID, Process.myPid())
                .putInt(RESTART_PRIMARY_PID, primaryProcessId(profileUser))
                .commit())
        }
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitCompanionRestartPrepared", "passed") })
    }

    private fun verifyCompanionRestart(
        profileUser: Int,
        vpnSmoke: VpnPolicySmoke,
        savedPreferences: SharedPrimaryPreferences,
    ) {
        val checkpoint = companionRestartCheckpoint()
        val oldCompanionPid = checkpoint.getInt(RESTART_COMPANION_PID, 0)
        val primaryPid = checkpoint.getInt(RESTART_PRIMARY_PID, 0)
        check(oldCompanionPid > 0 && primaryPid > 0) { "The Companion restart checkpoint has no process IDs" }
        assertNotEquals("Companion must run in a new process", oldCompanionPid, Process.myPid())
        assertEquals("Primary must keep its process across Companion restart", primaryPid, primaryProcessId(profileUser))

        val permission = singleStatusReadGrant(profileUser)
        assertTrue("Companion's persisted grant URI changed",
            permission.uri.toString() == checkpoint.getString(RESTART_URI, null))
        assertEquals("Companion's grant persistence time changed",
            checkpoint.getLong(RESTART_PERSISTED_TIME, -1), permission.persistedTime)
        val oldNonce = checkNotNull(checkpoint.getString(RESTART_NONCE, null)) {
            "The restart checkpoint has no session nonce"
        }

        // Wait for startup to sync the persisted grant before opening UI or querying the Provider.
        awaitStoppedWithPreferences(savedPreferences)
        val connection = checkNotNull(companionRuntime.liveConnection())
        assertTrue("Companion reused its expired session nonce", oldNonce != connection.nonce)
        val uri = qualifiedStatusUri(permission.uri, profileUser)
        val bridge = assertProviderBridge(uri)
        assertArrayEquals("Primary accepted the previous Companion nonce", longArrayOf(), bridge.readPreferences(oldNonce))

        openCompanionStatusSharing(connected = true)
        vpnSmoke.verify { wanted ->
            val expected = savedPreferences.copy(vpnWanted = wanted)
            assertSame(connection, companionRuntime.liveConnection())
            assertShownPreferences(expected)
            assertBridgePreferences(bridge, expected)
            assertStatusReadGrantUnchanged(profileUser, permission)
        }

        click(R.string.status_sharing_revoke)
        assertStatusSharingCleared(profileUser, uri)
        assertBridgeDenied(bridge, connection.nonce)
        assertConnectionClosed(connection)
        assertVpnDisconnected()
        assertEquals("Primary changed process during restart verification", primaryPid, primaryProcessId(profileUser))
        assertTrue("Could not clear the Companion restart checkpoint", checkpoint.edit().clear().commit())
        vpnSmoke.clearMainUserPolicy()
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitCompanionRestart", "passed") })
    }

    private fun companionRestartCheckpoint(): SharedPreferences {
        assertEquals("${app.packageName}.test", instrumentation.context.packageName)
        assertTrue("Companion restart requires a debug target APK",
            app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        // Instrumentation runs under the target UID, so its private checkpoint belongs in target storage.
        return app.getSharedPreferences("tekit-instrumentation-companion-restart", Context.MODE_PRIVATE)
    }

    private fun withDockAssistant(verify: () -> Unit) {
        val original = Settings.Secure.getString(resolver, ASSISTANT_SETTING)
        val dock = ComponentName(app, DockActivity::class.java).flattenToString()
        var failure: Throwable? = null
        try {
            assertTrue("Could not select Dock as the Main User Assistant",
                Settings.Secure.putString(resolver, ASSISTANT_SETTING, dock))
            assertEquals("Main User did not select Dock as Assistant", dock,
                Settings.Secure.getString(resolver, ASSISTANT_SETTING))
            verify()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                assertTrue("Could not restore the original Main User Assistant",
                    Settings.Secure.putString(resolver, ASSISTANT_SETTING, original))
                assertEquals("Main User Assistant was not restored", original,
                    Settings.Secure.getString(resolver, ASSISTANT_SETTING))
            } catch (cleanupFailure: Throwable) {
                if (failure == null) throw cleanupFailure
                failure.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun longPressHome(): String {
        val home = device.findObject(By.res("com.android.systemui", "home"))
        if (home != null) {
            // Touch and hold the navigation button without relying on its long-click metadata.
            home.longClick()
            return "SystemUI Home button"
        }

        val input = instrumentation.uiAutomation
        val downTime = SystemClock.uptimeMillis()
        fun homeKey(action: Int, repeat: Int = 0, flags: Int = 0) = KeyEvent(
            downTime, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_HOME, repeat, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD,
        )
        val down = homeKey(KeyEvent.ACTION_DOWN)
        assertTrue("Android rejected Home down", input.injectInputEvent(down, true))
        try {
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong())
            val held = homeKey(KeyEvent.ACTION_DOWN, repeat = 1, flags = KeyEvent.FLAG_LONG_PRESS)
            assertTrue("Android rejected Home repeat", input.injectInputEvent(held, true))
        } finally {
            assertTrue("Android rejected Home up", input.injectInputEvent(homeKey(KeyEvent.ACTION_UP), true))
        }
        return "Home key (no visible SystemUI Home button)"
    }

    private fun verifyForwardedDock(profileUser: Int, useHomeGesture: Boolean) {
        val primaryForeground = resumedActivity(profileUser, PrimaryConnectionActivity::class.java)
        val entry = if (useHomeGesture) {
            longPressHome()
        } else {
            startAssistantDock()
            "Explicit Assistant request"
        }
        val appGrid = exactText(R.string.dock_all_apps)
        if (device.wait(Until.hasObject(appGrid), UI_TIMEOUT_MS) != true) {
            val diagnostics = if (useHomeGesture) " (${homeGestureDiagnostics()})" else ""
            throw AssertionError("$entry did not open the Managed Profile Dock$diagnostics")
        }
        findText(R.string.dock_console)
        assertFalse(device.hasObject(exactText(R.string.dock_unavailable)))
        assertFalse(device.hasObject(exactText(R.string.dock_close_all)))
        resumedActivity(profileUser, DockActivity::class.java)

        assertTrue(device.pressBack())
        assertTrue("Primary Dock did not close", device.wait(Until.gone(appGrid), UI_TIMEOUT_MS) == true)
        findText(R.string.status_sharing_shared)
        device.waitForIdle()
        assertEquals(primaryForeground, resumedActivity(profileUser, PrimaryConnectionActivity::class.java))
    }

    private fun homeGestureDiagnostics(): String {
        val resumed = resumedActivityRecords().firstNotNullOfOrNull { RESUMED_COMPONENT.find(it)?.value }
        val windowPolicy = shell("dumpsys -t 2 window policy").lineSequence().map(String::trim)
        val keyPolicy = windowPolicy.firstOrNull { it.startsWith("mLongPressOnHomeBehavior=") }
            ?.substringAfter('=') ?: "unknown"
        val navigationBarReported = windowPolicy.any { it.startsWith("mNavigationBar=") }
        val provisioned = Settings.Global.getInt(resolver, "device_provisioned", -1)
        val userSetup = Settings.Secure.getInt(resolver, "user_setup_complete", -1)
        return "foreground package=${device.currentPackageName}, resumed=${resumed ?: "unknown"}, " +
            "Home key policy=$keyPolicy, navigation bar reported=$navigationBarReported, " +
            "device_provisioned=$provisioned, user_setup_complete=$userSetup"
    }

    private fun startLauncher() {
        app.startActivity(
            Intent.makeMainActivity(ComponentName(app, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
        )
    }

    private fun startAssistantDock() {
        instrumentation.startActivitySync(Intent(app, DockActivity::class.java)
            .setAction(Intent.ACTION_ASSIST)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun resumedActivity(userId: Int, activity: Class<out Activity>): String {
        val component = ComponentName(app, activity).flattenToShortString()
        val resumed = resumedActivityRecords()
        assertEquals("Expected one resumed activity, found $resumed", 1, resumed.size)
        return resumed.single().also {
            assertTrue("Expected user $userId and $component to be resumed, found $it", " u$userId $component " in it)
        }
    }

    private fun resumedActivityRecords(): List<String> =
        shell("dumpsys activity activities")
            .lineSequence().map(String::trim)
            .filter { it.startsWith("mResumedActivity: ActivityRecord{") }.toList()

    private fun assertConnectionClosed(connection: PrimaryPreferenceSync.Connection) {
        assertFalse("The old Companion connection is still open", connection.isOpen())
        assertNull("The old Companion connection returned saved preferences", connection.readPreferences())
        assertFalse("The old Companion connection accepted a Dock request", connection.openDock())
    }

    private fun assertDockIdle(originalForeground: String) {
        findText(R.string.status_sharing_pair_instructions)
        device.waitForIdle()
        assertEquals(originalForeground, resumedActivity(Endpoints.USER_ID, CompanionConnectionActivity::class.java))
        assertFalse("Primary Dock opened after revocation", device.hasObject(exactText(R.string.dock_all_apps)))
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
        findText(R.string.companion_connection_status)
        findText(if (connected) R.string.companion_connection_connected else R.string.companion_connection_disconnected)
        findText(R.string.vpn_intent_title)
        findText(if (connected) R.string.vpn_intent_off else R.string.vpn_intent_unknown)
        findText(R.string.vpn_policy_title)
        findText(R.string.vpn_state_stopped)
        assertTrue("Companion did not show its VPN service row", device.hasObject(exactText(R.string.network_vpn_state)))
        if (!connected) {
            for (label in listOf(R.string.vpn_intent_on, R.string.vpn_intent_off)) {
                assertFalse("Disconnected Companion showed ${app.getString(label)}", device.hasObject(exactText(label)))
            }
        }
        for (label in listOf(
            R.string.network_vpn_switch, R.string.network_vpn_start, R.string.network_vpn_retry,
            R.string.vpn_recovery_authorize,
        )) {
            assertFalse(
                "Companion offered ${app.getString(label)} without a live on value",
                device.hasObject(exactText(label)),
            )
        }
        awaitPageText(R.string.vpn_recovery_settings)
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
        assertFalse(device.hasObject(exactText(R.string.accessibility_health_service)))
        assertFalse(device.hasObject(exactText(R.string.accessibility_health_open_settings)))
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
        assertEquals("The profile smoke requires the test app's existing WRITE_SECURE_SETTINGS permission",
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
        val expected = SharedPrimaryPreferences(autoActivation = false, vpnWanted = vpnWanted)
        assertShownPreferences(expected)
        val previousNonce = checkNotNull(companionRuntime.liveConnection()).nonce

        withStoppedProfile(profileUser, profile) {
            findText(R.string.status_sharing_unavailable)
            assertPreferencesHidden()
            assertStatusReadGrantUnchanged(profileUser, permission)
            assertThrows(RemoteException::class.java) { bridge.readPreferences(previousNonce) }
            whileStopped()
        }

        afterUnlock()
        assertShownPreferences(expected)
        assertShownPreference(R.string.accessibility_health_service, R.string.accessibility_health_disabled)
        assertStatusReadGrantUnchanged(profileUser, permission)
        val restoredBridge = assertProviderBridge(uri)
        assertNotEquals(bridge.asBinder(), restoredBridge.asBinder())
        assertArrayEquals(longArrayOf(), restoredBridge.readPreferences(previousNonce))
        assertBridgePreferences(restoredBridge, expected)
        assertEquals(expected, companionRuntime.livePrimaryPreferences.value)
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
        val previousNonce = checkNotNull(companionRuntime.liveConnection()).nonce
        withTemporaryProfilePointer(missingProfile) {
            assertBridgeDenied(bridge, previousNonce)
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
        assertArrayEquals(longArrayOf(), bridge.readPreferences(previousNonce))

        launchPrimarySettings(profileUser)
        assertPrimarySettingsVisible()
        val primaryPid = primaryProcessId(profileUser)
        val settingsNonce = checkNotNull(companionRuntime.liveConnection()).nonce
        withTemporaryProfilePointer(missingProfile) {
            assertPrimaryReinstallStatus()
            assertEquals("The open Settings screen must check access in its existing process",
                primaryPid, primaryProcessId(profileUser))
            assertBridgeDenied(bridge, settingsNonce)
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
        val statusNonce = checkNotNull(companionRuntime.liveConnection()).nonce
        withTemporaryProfilePointer(missingProfile) {
            assertPrimaryReinstallStatus()
            assertBridgeDenied(bridge, statusNonce)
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
        assertProviderBridge(uri)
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

    private fun assertBridgeDenied(bridge: IPrimaryBridge, nonce: String) {
        assertThrows(SecurityException::class.java) { bridge.readPreferences(nonce) }
        val endpoint = ICompanionEndpoint.Stub.asInterface(Binder())
        assertThrows(SecurityException::class.java) { bridge.sync(nonce, endpoint, true) }
    }

    private fun assertBridgePreferences(bridge: IPrimaryBridge, expected: SharedPrimaryPreferences) {
        val connection = checkNotNull(companionRuntime.liveConnection())
        assertEquals(bridge.asBinder(), connection.binder)
        assertArrayEquals(
            longArrayOf(if (expected.autoActivation) 1L else 0L, if (expected.vpnWanted) 1L else 0L),
            bridge.readPreferences(connection.nonce),
        )
    }

    private fun assertProviderBridge(uri: Uri): IPrimaryBridge =
        checkNotNull(resolver.query(uri, null, null, null, null)).use { cursor ->
            assertEquals(0, cursor.columnCount)
            assertEquals(0, cursor.count)
            val bridge = checkNotNull(readPrimaryBridge(cursor)) { "Provider did not return the Primary bridge" }
            val connection = companionRuntime.liveConnection()
            assertEquals(bridge.asBinder(), connection?.binder)
            assertEquals(uri.toString(), connection?.uri)
            bridge
        }

    private fun assertShownPreferences(expected: SharedPrimaryPreferences) {
        fun value(enabled: Boolean) =
            if (enabled) R.string.status_sharing_preference_on else R.string.status_sharing_preference_off

        assertShownPreference(R.string.status_sharing_auto_activation, value(expected.autoActivation))
        assertShownPreference(R.string.status_sharing_vpn_switch, value(expected.vpnWanted))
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

    private fun assertSaveDuringSync(bridge: IPrimaryBridge, profileUser: Int) {
        val nonce = UUID.randomUUID().toString()
        val endpoint = syncTestEndpoint(nonce, profileUser) {
            // Complete a real Primary save while the original sync is waiting for this reply.
            runCatching {
                withLocalStatusIdentity {
                    saveTestPreference(profileUser, StatusSharingPreferenceReceiver.SAVE_AUTO_ACTIVATION_OFF)
                }
            }.isSuccess
        }
        val reply = checkNotNull(bridge.sync(nonce, endpoint, false)) { "Sync failed during the Primary save" }
        assertArrayEquals(longArrayOf(0, 0), reply.getLongArray(SYNC_PREFERENCES))
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitSaveDuringSync", "passed") })
    }

    private fun assertRevokeDuringSync(bridge: IPrimaryBridge, profileUser: Int, revoke: () -> Unit) {
        val nonce = UUID.randomUUID().toString()
        val callbackEntered = CountDownLatch(1)
        val callbackReply = CompletableFuture<Boolean>()
        val endpoint = syncTestEndpoint(nonce, profileUser) {
            callbackEntered.countDown()
            try {
                callbackReply.get(2 * UI_TIMEOUT_MS, MILLISECONDS)
            } catch (_: TimeoutException) {
                callbackReply.complete(false)
                callbackReply.getNow(false)
            }
        }
        val startedAt = SystemClock.elapsedRealtime()
        val pending = FutureTask<Bundle?> { bridge.sync(nonce, endpoint, false) }
        thread(isDaemon = true, name = "status-sharing-sync", block = pending::run)
        try {
            assertTrue("Primary did not call the reverse endpoint", callbackEntered.await(UI_TIMEOUT_MS, MILLISECONDS))
            revoke()
            assertTrue("The reverse callback timed out during revocation", callbackReply.complete(true))
            assertNull(
                "Pending sync returned a snapshot after Primary revoked access",
                pending.get(UI_TIMEOUT_MS, MILLISECONDS),
            )
            assertTrue(
                "Sync reached the session timeout before revocation could be verified",
                profileResponseFresh(startedAt, SystemClock.elapsedRealtime()),
            )
        } finally {
            callbackReply.complete(false)
            pending.cancel(true)
        }
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitRevokeDuringSync", "passed") })
    }

    private fun syncTestEndpoint(nonce: String, profileUser: Int, onActive: () -> Boolean): ICompanionEndpoint =
        object : ICompanionEndpoint.Stub() {
            override fun isActive(challenge: String): Boolean {
                return challenge == nonce && matchesStatusPeer(Process.myUid(), Binder.getCallingUid(), profileUser) &&
                    onActive()
            }

            override fun take(token: Array<String?>): ParcelFileDescriptor? = null
            override fun resolve(
                token: String?,
                protocol: Int,
                source: ByteArray,
                sourcePort: Int,
                target: ByteArray,
                targetPort: Int,
            ): String? = null
        }

    private fun verifyLiveAccessibilityBinding(profileUser: Int) {
        val original = checkNotNull(companionRuntime.liveConnection())
        val preferences = checkNotNull(companionRuntime.livePrimaryPreferences.value)
        launchPrimarySettings(profileUser)
        openStatusFromPrimarySettings()
        awaitPageText(R.string.permission_accessibility)
        awaitPageText(R.string.state_disconnected)

        fun assertBinding(connected: Boolean, connection: PrimaryPreferenceSync.Connection) {
            val label = if (connected) R.string.state_connected else R.string.state_disconnected
            assertTrue(
                "Primary did not show ${app.getString(label)} for Companion accessibility",
                device.wait(Until.hasObject(exactText(label)), UI_TIMEOUT_MS) == true,
            )
            assertEquals(connected, EngineerModeActivationService.isConnected())
            assertSame(connection, companionRuntime.liveConnection())
            assertEquals(preferences, companionRuntime.livePrimaryPreferences.value)
        }

        // Simulate a binding in this process without starting the system service or changing settings.
        assertFalse(EngineerModeActivationService.isConnected())
        val service = EngineerModeActivationService()
        val initialize = service.javaClass.getDeclaredMethod("initializeConnection", Function0::class.java)
            .apply { isAccessible = true }
        val initialized: () -> Unit = {}
        val initializationFailed: () -> Unit = { throw SecurityException("Simulated service initialization failure") }
        val replacement = try {
            assertEquals(true, initialize.invoke(service, initialized))
            assertBinding(true, original)
            assertEquals(false, initialize.invoke(service, initializationFailed))
            assertBinding(false, original)
            assertEquals(true, initialize.invoke(service, initialized))
            assertBinding(true, original)

            original.close()
            runBlocking {
                withTimeout(UI_TIMEOUT_MS) { companionRuntime.livePrimaryPreferences.first { it != null } }
            }
            val next = checkNotNull(companionRuntime.liveConnection())
            assertNotEquals(original.nonce, next.nonce)
            assertBinding(true, next)
            next
        } finally {
            service.onUnbind(Intent())
        }
        assertBinding(false, replacement)
        instrumentation.sendStatus(2, Bundle().apply { putString("tekitLiveAccessibilityBinding", "passed") })
    }

    private fun saveTestPreference(profileUser: Int, action: String) {
        val component = ComponentName(app, StatusSharingPreferenceReceiver::class.java).flattenToShortString()
        val output = shell("am broadcast --user $profileUser -a $action -n $component")
        assertTrue(output, output.lineSequence().any { it.trim() == "Broadcast completed: result=${Activity.RESULT_OK}" })
    }

    private fun openPrimaryNetwork(profileUser: Int) {
        launchPrimarySettings(profileUser)
        click(R.string.tab_network)
        findText(R.string.vpn_work_title)
    }

    private fun openNetworkFromPrimaryStatus() {
        clickPageLink(R.string.vpn_connection, Direction.UP)
        findText(R.string.vpn_work_title)
    }

    private fun enablePrimaryVpn() {
        clickPageLink(R.string.network_advanced_title, Direction.UP)
        click(R.string.network_vpn_switch)
    }

    private fun assertPrimaryCompanionSetupOffered(installationConfirmed: Boolean) {
        awaitPageText(R.string.companion_connection_disconnected)
        awaitPageText(
            if (installationConfirmed) R.string.companion_installation_confirmed
            else R.string.companion_installation_unconfirmed,
        )
        val label = if (installationConfirmed) R.string.companion_reinstall_action else R.string.companion_install_action
        awaitPageText(label) { action ->
            assertTrue("${app.getString(label)} must be disabled with Daemon offline",
                generateSequence(action) { it.parent }.any { !it.isEnabled })
        }
        awaitPageText(R.string.msg_daemon_not_connected)
    }

    private fun connectCompanion(
        profileUser: Int,
        expected: SharedPrimaryPreferences,
        verifySingleQuery: Boolean = false,
    ): UriPermission {
        val existingUris = resolver.persistedUriPermissions.map { it.uri }.toSet()
        assertTrue(statusGrants(profileUser).isEmpty())
        assertVpnDisconnected()
        awaitPageText(R.string.connect_companion_action, Direction.UP) { action ->
            val handoff: () -> Unit = {
                action.click()
                if (expected.vpnWanted) {
                    runBlocking {
                        withTimeout(UI_TIMEOUT_MS) { companionRuntime.livePrimaryPreferences.first { it == expected } }
                    }
                } else {
                    awaitStoppedWithPreferences(expected)
                }
            }
            if (verifySingleQuery) assertSingleHandoffQuery(handoff) else handoff()
        }
        findText(R.string.tab_network)
        assertTrue(device.wait(Until.gone(exactText(R.string.connect_companion_action)), UI_TIMEOUT_MS) == true)
        awaitPageText(R.string.companion_connection_connected, Direction.UP)
        awaitPageText(R.string.companion_installation_confirmed)
        // Check the rest of the connection section, including rows below the current viewport.
        awaitPageText(
            R.string.network_kernel_title,
            absent = listOf(R.string.companion_install_action, R.string.companion_reinstall_action),
        )
        return singleStatusReadGrant(profileUser).also { grant ->
            assertEquals(existingUris + grant.uri, resolver.persistedUriPermissions.map { it.uri }.toSet())
        }
    }

    private fun assertSingleHandoffQuery(handoff: () -> Unit) {
        val traceFile = "/data/local/tmp/tekit-handoff-${UUID.randomUUID()}.txt"
        try {
            val connection = Closeable {
                assertEquals(
                    "Stopped IPC tracing. Dumping logs to: $traceFile",
                    shell("am trace-ipc stop --dump-file $traceFile").trim(),
                )
            }.use {
                assertEquals("Starting IPC tracing.", shell("am trace-ipc start").trim())
                handoff()
                checkNotNull(companionRuntime.liveConnection())
            }
            // Android 9 records each outgoing Binder query and groups identical call stacks.
            val queries = shell("cat $traceFile").splitToSequence("\nCount: ", "\nTraces for process: ")
                .filter { stack ->
                    "at android.content.ContentProviderProxy.query(" in stack &&
                        "at app.tekit.sharing.CompanionStatusSharing.queryPrimary(" in stack
                }
                .sumOf { it.substringBefore('\n').toLong() }
            assertEquals("Companion Provider queries before the first live preferences", 1L, queries)
            assertSame(connection, companionRuntime.liveConnection())
        } finally {
            shell("rm -f $traceFile")
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun assertVpnDisconnected() = awaitStoppedWithPreferences(null)

    private fun awaitStoppedWithPreferences(expected: SharedPrimaryPreferences?) {
        val preferences = companionRuntime.livePrimaryPreferences
        val reached = runBlocking {
            withTimeoutOrNull(UI_TIMEOUT_MS) {
                combine(preferences, VpnController.state) { saved, service ->
                    saved == expected && service == VpnState.Stopped
                }.first { it }
            }
        }
        assertTrue(
            "Companion expected preferences=$expected and a stopped VPN service. " +
                "preferences=${preferences.value} and service=${VpnController.state.value}.",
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

    private fun clickPageLink(label: Int, direction: Direction = Direction.DOWN) =
        awaitPageText(label, direction) { it.click() }

    private fun awaitPageText(
        label: Int,
        direction: Direction = Direction.DOWN,
        absent: List<Int> = emptyList(),
        onFound: (UiObject2) -> Unit = {},
    ) {
        val selector = exactText(label)
        val page = By.pkg(app.packageName).scrollable(true)
        val deadline = SystemClock.elapsedRealtime() + UI_TIMEOUT_MS
        do {
            try {
                val target = device.wait(Until.findObject(selector), 200L)
                for (unexpected in absent) {
                    assertFalse("Primary showed ${app.getString(unexpected)} before ${app.getString(label)}",
                        device.hasObject(exactText(unexpected)))
                }
                if (target != null) {
                    onFound(target)
                    return
                }
                device.findObject(page)?.scroll(direction, if (absent.isEmpty()) 0.7f else 0.5f)
            } catch (_: StaleObjectException) {
                // Scrolling can replace Compose accessibility nodes. Resolve them again on the next pass.
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Tekit did not show ${app.getString(label)}")
    }

    private fun click(label: Int) {
        checkNotNull(device.wait(Until.findObject(exactText(label)), UI_TIMEOUT_MS)) {
            "Tekit did not offer ${app.getString(label)}"
        }.click()
    }

    private fun exactText(label: Int) = By.pkg(app.packageName).text(app.getString(label))

    private companion object {
        val USER_LIST_ENTRY = Regex("""UserInfo\{(\d+):[^{}]+:[\da-fA-F]+\}(?: running)?""")
        val RESUMED_COMPONENT = Regex("""\bu\d+ [\w.]+/[\w.$]+""")
        const val ASSISTANT_SETTING = "assistant"
        const val RESTART_URI = "uri"
        const val RESTART_PERSISTED_TIME = "persisted_time"
        const val RESTART_NONCE = "nonce"
        const val RESTART_COMPANION_PID = "companion_pid"
        const val RESTART_PRIMARY_PID = "primary_pid"
        const val UI_TIMEOUT_MS = 10_000L
    }
}
