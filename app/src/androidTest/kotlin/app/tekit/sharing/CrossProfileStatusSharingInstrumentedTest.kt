package app.tekit.sharing

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.R
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints
import app.tekit.sharing.testfixture.StatusSharingPreferenceReceiver
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.CrossProfileVpnState
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnProcessMode
import app.tekit.vpn.VpnState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @get:Rule
    val timeout: Timeout = Timeout.seconds(if (vpnSmokeEnabled) 120 else 75)

    @get:Rule
    val uiOnFailure: TestWatcher = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            if (vpnSmokeEnabled) return
            val visible = runCatching {
                device.findObjects(By.pkg(app.packageName)).asSequence()
                    .mapNotNull { it.text ?: it.contentDescription }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(8)
                    .joinToString(" | ") { it.take(80) }
            }.getOrElse { "unavailable (${it.javaClass.simpleName})" }
            error.addSuppressed(AssertionError("Visible Tekit controls: ${visible.ifBlank { "none" }}"))
        }
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val resolver get() = app.contentResolver
    private val device by lazy { UiDevice.getInstance(instrumentation) }

    @Test
    fun confirmsStatusSharingAndRevokesItIndependentlyOfVpnPairing() {
        val profileArgument = InstrumentationRegistry.getArguments().getString("managedProfileUser")
        assumeNotNull(profileArgument)
        val profileUser = checkNotNull(profileArgument).toInt()
        assertEquals(Endpoints.USER_ID, currentUserId())
        assertEquals(VpnProcessMode.FORWARDER, VpnProcessMode.current)
        assertTrue(profileUser in 1..Endpoints.MAX_USER_ID)
        val profile = UserHandle.getUserHandleForUid(profileUser * Endpoints.USER_ID_RANGE)
        assertTrue(profile in checkNotNull(app.getSystemService(UserManager::class.java)).userProfiles)

        findText(R.string.status_sharing_unpaired)
        click(R.string.status_sharing_pair_action)
        click(R.string.status_sharing_pair_action, dialogButton = true)
        findText(R.string.status_sharing_receive_explanation)
        assertTrue(statusGrants(profileUser).isEmpty())
        click(R.string.status_sharing_receive_action, dialogButton = true)

        assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_on)
        assertShownPreference(R.string.status_sharing_vpn_switch, R.string.status_sharing_preference_off)
        val permission = statusGrants(profileUser).single()
        assertTrue(permission.isReadPermission)
        assertFalse(permission.isWritePermission)
        val uri = permission.uri.buildUpon().encodedAuthority("$profileUser@${app.packageName}.status-sharing").build()
        assertProviderPreferences(uri, SharedPrimaryPreferences(true, false))
        assertVpnUnpairedAndOff(profileUser)

        saveAutoActivationOff(profileUser)
        assertTrue("Companion did not refresh the visible preferences", device.wait(
            Until.gone(By.pkg(app.packageName).text(app.getString(R.string.status_sharing_preference_on))),
            UI_TIMEOUT_MS,
        ) == true)
        assertShownPreference(R.string.status_sharing_auto_activation, R.string.status_sharing_preference_off)
        assertShownPreference(R.string.status_sharing_vpn_switch, R.string.status_sharing_preference_off)
        val refreshedPermission = statusGrants(profileUser).single()
        assertEquals(permission.uri, refreshedPermission.uri)
        assertEquals(permission.persistedTime, refreshedPermission.persistedTime)
        assertTrue(refreshedPermission.isReadPermission)
        assertFalse(refreshedPermission.isWritePermission)
        assertProviderPreferences(uri, SharedPrimaryPreferences(false, false))
        assertVpnUnpairedAndOff(profileUser)

        pairVpn(profileUser)
        assertTrue(hasVpnGrant(profileUser))

        app.startActivity(ProfileStatusSharingActivity.intent(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        findText(R.string.status_sharing_auto_activation)
        click(R.string.status_sharing_revoke)
        findText(R.string.status_sharing_pair_instructions)
        assertTrue(statusGrants(profileUser).isEmpty())
        assertThrows(SecurityException::class.java) { resolver.query(uri, null, null, null, null)?.close() }
        assertTrue(hasVpnGrant(profileUser))
        assertVpnPairedAndOff()

        if (vpnSmokeEnabled) {
            VpnPolicySmoke(app, profileUser, ::shell).verify()
            assertTrue(hasVpnGrant(profileUser))
            assertTrue(statusGrants(profileUser).isEmpty())
            instrumentation.sendStatus(2, Bundle().apply { putString("tekitVpnSmoke", "passed") })
        }
    }

    private fun assertProviderPreferences(uri: Uri, expected: SharedPrimaryPreferences) {
        checkNotNull(resolver.query(uri, null, null, null, null)).use { cursor ->
            assertArrayEquals(STATUS_COLUMNS, cursor.columnNames)
            assertEquals(1, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals(expected, decodeStatusValues(cursor.getLong(0), cursor.getLong(1)))
        }
    }

    private fun assertShownPreference(label: Int, value: Int) {
        val labelSelector = By.pkg(app.packageName).text(app.getString(label))
        val valueSelector = By.pkg(app.packageName).text(app.getString(value))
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

    private fun pairVpn(profileUser: Int) {
        val component = "${app.packageName}/.sharing.testfixture.PrimaryVpnPairingLauncherActivity"
        val output = shell("am start -W --user $profileUser -n $component")
        assertTrue(output, !output.contains("Error:") && !output.contains("Status: timeout"))
        findText(R.string.vpn_grant_message)
        click(R.string.vpn_grant_continue, dialogButton = true)
        val paired = runBlocking {
            withTimeoutOrNull(UI_TIMEOUT_MS) { CrossProfileVpnSession.state.first { it == CrossProfileVpnState.Connected } }
        }
        assertEquals("Companion did not establish the VPN Binder session", CrossProfileVpnState.Connected, paired)
        assertVpnPairedAndOff()
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun assertVpnUnpairedAndOff(profileUser: Int) {
        assertFalse(hasVpnGrant(profileUser))
        assertEquals(CrossProfileVpnState.Disconnected, CrossProfileVpnSession.state.value)
        assertNull(CrossProfileVpnSession.vpnWanted.value)
        assertCompanionVpnStopped()
    }

    private fun assertVpnPairedAndOff() {
        assertEquals(CrossProfileVpnState.Connected, CrossProfileVpnSession.state.value)
        assertEquals(false, CrossProfileVpnSession.vpnWanted.value)
        assertCompanionVpnStopped()
    }

    private fun assertCompanionVpnStopped() {
        val state = VpnController.state.value
        assertTrue("Companion (user ${currentUserId()}) VPN service is ${state.javaClass.simpleName}",
            state == VpnState.Stopped)
    }

    private fun hasVpnGrant(profileUser: Int): Boolean {
        val local = Uri.parse("content://${app.packageName}.vpn-session/connect/$profileUser")
        val qualified = local.buildUpon().encodedAuthority("$profileUser@${app.packageName}.vpn-session").build()
        return resolver.persistedUriPermissions.any {
            it.isReadPermission && !it.isWritePermission && (it.uri == qualified || it.uri == local)
        }
    }

    private fun statusGrants(profileUser: Int) = resolver.persistedUriPermissions.filter {
        it.uri.authority?.substringAfter('@') == "${app.packageName}.status-sharing" &&
            parseStatusGrantPath(it.uri.encodedPath.orEmpty())?.userId == profileUser
    }

    private fun findText(label: Int) = checkNotNull(device.wait(
        Until.findObject(By.pkg(app.packageName).textContains(app.getString(label))), UI_TIMEOUT_MS,
    )) { "Tekit did not show ${app.getString(label)}" }

    private fun click(label: Int, dialogButton: Boolean = false) {
        val button = By.pkg(app.packageName).text(app.getString(label))
        if (dialogButton) button.res("android", "button1")
        checkNotNull(device.wait(Until.findObject(button), UI_TIMEOUT_MS)) {
            "Tekit did not offer ${app.getString(label)}"
        }.click()
    }

    private companion object {
        const val UI_TIMEOUT_MS = 10_000L
    }
}
