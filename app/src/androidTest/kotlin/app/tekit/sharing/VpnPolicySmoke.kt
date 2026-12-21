package app.tekit.sharing

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.companion.CompanionRuntime
import app.tekit.currentUserId
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.protocol.Endpoints
import app.tekit.sharing.testfixture.MainUserVpnConsentSmokeActivity
import app.tekit.sharing.testfixture.MainUserVpnPolicySmokeMain
import app.tekit.sharing.testfixture.VPN_OWNER_SMOKE_ADDRESS
import app.tekit.sharing.testfixture.VPN_OWNER_SMOKE_TIMEOUT_MS
import app.tekit.sharing.testfixture.VpnOwnerSmokeResult
import app.tekit.sharing.testfixture.VpnPolicySmokeReceiver
import app.tekit.sharing.testfixture.VpnPolicySmokeState
import app.tekit.sharing.testfixture.isVpnPolicySmokeEmulator
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.ALWAYS_ON_VPN_LOCKDOWN
import app.tekit.vpn.ALWAYS_ON_VPN_PACKAGE
import app.tekit.vpn.TekitVpnService
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.isForwarderTunAttachedForSmoke
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** Checks both users' policy, TUN handoff, socket owner routing and DNS traffic. */
internal class VpnPolicySmoke(
    private val app: Context,
    private val companionRuntime: CompanionRuntime,
    private val profileUser: Int,
    private val shell: (String) -> String,
) {
    private val component = ComponentName(app, VpnPolicySmokeReceiver::class.java).flattenToShortString()
    private val vpnServiceComponent = ComponentName(app, TekitVpnService::class.java).flattenToShortString()
    private val primaryVpnServiceRecord =
        Regex("""\* ServiceRecord\{\S+ u$profileUser ${Regex.escape(vpnServiceComponent)}\}""")
    private val primarySide = "Primary (user $profileUser)"
    private val companionSide = "Companion (user ${currentUserId()})"

    fun configureMainUserPolicy() {
        assertTrue("VPN smoke requires an Android 9 x86_64 emulator", isVpnPolicySmokeEmulator())
        assertEquals("The fixture must configure only Main User", Endpoints.USER_ID, currentUserId())
        assertMainUserPolicy(selected = null)
        assertNotNull("Main User must start without VPN authorization", VpnService.prepare(app))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.startActivitySync(
            Intent(app, MainUserVpnConsentSmokeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val device = UiDevice.getInstance(instrumentation)
        val allow = checkNotNull(device.wait(Until.findObject(By.res("android", "button1").pkg(VPN_DIALOGS)), 10_000)) {
            "Android did not offer the VPN confirmation for Companion"
        }
        allow.click()
        check(device.wait(Until.gone(By.pkg(VPN_DIALOGS)), 10_000) == true) {
            "Android VPN confirmation did not close"
        }
        assertNull("Android did not record VPN consent for Companion", VpnService.prepare(app))
        assertMainUserPolicy(selected = null)
        val provider = mainUserPolicy("enable")
        assertEquals(policyReport(app.packageName), provider)
        assertMainUserPolicyRetained()
    }

    fun clearMainUserPolicy() {
        assertMainUserPolicyRetained()
        assertEquals(policyReport(null), mainUserPolicy("clear"))
        assertMainUserPolicy(selected = null)
    }

    private fun assertMainUserPolicyRetained() = assertMainUserPolicy(selected = app.packageName)

    private fun assertMainUserPolicy(selected: String?) {
        assertEquals("The live Always-on provider in Main User", policyReport(selected), mainUserPolicy("read"))
        val lockdown = shell("settings --user 0 get secure always_on_vpn_lockdown").trim()
        if (selected == null) {
            assertTrue("An unconfigured Main User VPN must not hold Lockdown, found $lockdown",
                lockdown == "null" || lockdown == "0")
        } else {
            assertEquals("Main User Lockdown", "1", lockdown)
        }
    }

    private fun mainUserPolicy(action: String): String {
        val base = app.applicationInfo.sourceDir
        check(INSTALLED_BASE.matches(base)) { "Unexpected Companion base APK path: $base" }
        return shell(
            "su 1000 /system/bin/env CLASSPATH=$base /system/bin/app_process /system/bin " +
                "${MainUserVpnPolicySmokeMain::class.java.name} $action",
        ).trim()
    }

    private fun policyReport(selected: String?) = "TEKIT_MAIN_VPN_POLICY selected=$selected"

    fun disableBeforeConnecting() {
        val before = readPrimaryState()
        assertTrue(
            "$primarySide expected the default VPN intent to be on. Reported $before",
            before.startsWith("wanted=true "),
        )
        requestPrimary(VpnPolicySmokeReceiver.DISABLE)
        awaitPrimaryDisconnected(wanted = false)
    }

    private fun awaitPrimaryDisconnected(wanted: Boolean) {
        val expected = VpnPolicySmokeState.expected(wanted).copy(connected = false).report()
        val deadline = SystemClock.elapsedRealtime() + SETTLE_TIMEOUT_MS
        var actual: String
        do {
            actual = readPrimaryState()
            if (actual == expected) return
            Thread.sleep(POLL_INTERVAL_MS)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("$primarySide expected $expected before connecting. Reported $actual")
    }

    fun verify(whileRunning: VpnPolicySmoke.() -> Unit = {}, assertSavedPreference: (Boolean) -> Unit = {}) {
        assertTrue("VPN smoke requires an Android 9 x86_64 emulator", isVpnPolicySmokeEmulator())
        assertOwnerlessCompanion(app)
        assertFalse("The ownerless forwarding smoke must run without Daemon", DaemonRegistry.isConnected())
        awaitBoth(wanted = false, phase = "before start")
        assertSavedPreference(false)

        withVpnDisable {
            startBoth()
            assertSavedPreference(true)
            whileRunning()
        }
        assertSavedPreference(false)
        assertMainUserPolicyRetained()
    }

    fun verifyDaemonPolicyRecovery() {
        assertOwnerlessCompanion(app)
        assertTrue("Companion must be attached to the real Daemon", DaemonRegistry.isConnected())
        assertMainUserPolicy(selected = null)
        awaitBoth(wanted = false, phase = "before Daemon VPN policy recovery")
        withVpnDisable {
            startBoth()
            assertMainUserPolicyRetained()
        }
        // Companion stops forwarding before attempting to clear the policy through Daemon.
        val deadline = SystemClock.elapsedRealtime() + SETTLE_TIMEOUT_MS
        val resolver = app.contentResolver
        while (Settings.Secure.getString(resolver, ALWAYS_ON_VPN_PACKAGE) != null ||
            Settings.Secure.getInt(resolver, ALWAYS_ON_VPN_LOCKDOWN, 0) != 0
        ) {
            check(SystemClock.elapsedRealtime() < deadline) { "Daemon did not clear Main User VPN policy" }
            Thread.sleep(POLL_INTERVAL_MS)
        }
        assertTrue("The Daemon must remain attached after clearing VPN policy", DaemonRegistry.isConnected())
        assertMainUserPolicy(selected = null)
    }

    fun prepareForCompanionRestart(saveCheckpoint: () -> Unit) {
        awaitBoth(wanted = false, phase = "before preparing for Companion restart")
        withVpnDisable(disableOnSuccess = false) {
            startBoth()
            saveCheckpoint()
        }
    }

    fun startBoth() {
        requestPrimary(VpnPolicySmokeReceiver.START)
        awaitBoth(wanted = true, phase = "after start")
    }

    fun <T> verifyDisconnectedStart(enable: () -> Unit, reconnect: () -> T): T {
        awaitPrimaryDisconnected(wanted = false)
        return withVpnDisable {
            enable()
            awaitPrimaryDisconnected(wanted = true)
            assertNull(
                "$companionSide received preferences before reconnecting",
                companionRuntime.livePrimaryPreferences.value,
            )
            assertEquals("$companionSide started before reconnecting", VpnState.Stopped, VpnController.state.value)
            assertFalse("$companionSide attached a TUN before reconnecting", isForwarderTunAttachedForSmoke())
            reconnect().also { awaitBoth(wanted = true, phase = "after reconnecting") }
        }
    }

    private inline fun <T> withVpnDisable(disableOnSuccess: Boolean = true, verify: () -> T): T {
        var failure: Throwable? = null
        try {
            return verify()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (disableOnSuccess || failure != null) {
                try {
                    requestPrimary(VpnPolicySmokeReceiver.DISABLE)
                    if (failure == null) awaitBoth(wanted = false, phase = "after disable")
                } catch (cleanupFailure: Throwable) {
                    if (failure == null) throw cleanupFailure
                    failure.addSuppressed(cleanupFailure)
                }
            }
        }
    }

    fun awaitProfileUnavailable(phase: String) {
        awaitState(phase, wanted = null)
        assertMainUserPolicyRetained()
    }

    fun finishAfterGrantRevocation() {
        awaitProfileUnavailable("after revoking the live grant with VPN still wanted")
        assertTrue("$primarySide must retain the on intent", readPrimaryState().startsWith("wanted=true "))
        assertPrimaryCoreRunning("after Companion lost its grant")
        requestPrimary(VpnPolicySmokeReceiver.DISABLE)
        awaitPrimaryDisconnected(wanted = false)
    }

    fun assertPrimaryCoreRunning(phase: String) {
        assertTrue("$primarySide expected its VPN service to be active $phase", hasPrimaryVpnService())
    }

    fun awaitPrimaryCoreStoppedWithPolicy() {
        val deadline = SystemClock.elapsedRealtime() + SETTLE_TIMEOUT_MS
        while (hasPrimaryVpnService()) {
            assertTrue("$primarySide VPN service stayed active without the profile pointer",
                SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(POLL_INTERVAL_MS)
        }
        assertEquals("$primarySide retained Always-on VPN selection", app.packageName,
            shell("settings --user $profileUser get secure always_on_vpn_app").trim())
        assertEquals("$primarySide retained VPN Lockdown", "1",
            shell("settings --user $profileUser get secure always_on_vpn_lockdown").trim())
    }

    private fun hasPrimaryVpnService(): Boolean {
        // The debug READ action requires Primary authority. Activity Manager can observe the service during pointer loss.
        val dump = shell("dumpsys -t 2 activity services $vpnServiceComponent").trim()
        val lines = dump.lineSequence().map(String::trim)
        check(lines.firstOrNull() == "ACTIVITY MANAGER SERVICES (dumpsys activity services)" &&
            !dump.contains("DUMP TIMEOUT")) { "$primarySide did not return a complete VPN service dump" }
        return lines.any(primaryVpnServiceRecord::matches)
    }

    fun awaitProfilePointerRecovery() = awaitBoth(wanted = true, phase = "after restoring the profile pointer")

    fun awaitProfileRestartRecovery() {
        val phase = "after restarting the profile"
        // The debug READ broadcast can bring Primary up. Require a live TUN before using it.
        awaitState(phase, wanted = true)
        awaitBoth(wanted = true, phase = phase)
    }

    fun verifyOwners(phase: String) {
        assertTrue("$companionSide expected TUN acknowledgment $phase", isForwarderTunAttachedForSmoke())
        val port = requestPrimary(VpnPolicySmokeReceiver.CHECK_OWNERS)?.toIntOrNull()
        check(port != null && port in 1..65535) { "$primarySide did not return a probe port $phase" }
        val result = Socket().use { socket ->
            socket.soTimeout = VPN_OWNER_SMOKE_TIMEOUT_MS
            socket.connect(InetSocketAddress(VPN_OWNER_SMOKE_ADDRESS, port), VPN_OWNER_SMOKE_TIMEOUT_MS)
            VpnOwnerSmokeResult.entries.getOrNull(socket.getInputStream().read())
        }
        assertEquals("VPN owner routing $phase", VpnOwnerSmokeResult.PASSED, result)
    }

    fun verifyTraffic(phase: String) {
        assertTrue("$companionSide expected TUN acknowledgment $phase", isForwarderTunAttachedForSmoke())
        val testUid = app.packageManager.getApplicationInfo(TRAFFIC_PACKAGE, 0).uid
        val testAppId = testUid % Endpoints.USER_ID_RANGE
        assertNotEquals("VPN traffic sender must have a different app ID from Tekit",
            app.applicationInfo.uid % Endpoints.USER_ID_RANGE, testAppId)

        val primaryInterface = requestTraffic(profileUser, primarySide, testAppId, phase)
        val companionInterface = requestTraffic(Endpoints.USER_ID, companionSide, testAppId, phase)
        assertNotEquals("Primary and Companion must report different TUN interfaces $phase",
            primaryInterface, companionInterface)
    }

    private fun requestTraffic(userId: Int, side: String, appId: Int, phase: String): String {
        val probe = "$side VPN traffic $phase"
        val report = requestBroadcast(
            "am broadcast --user $userId --include-stopped-packages -a $TRAFFIC_ACTION -n $TRAFFIC_COMPONENT",
            probe,
        )
        val traffic = checkNotNull(report?.let(TRAFFIC_RESULT::matchEntire)) {
            "$probe expected a sender UID and TUN interface. Reported $report"
        }
        assertEquals("$probe sender UID", userId * Endpoints.USER_ID_RANGE + appId, traffic.groupValues[1].toInt())
        return traffic.groupValues[2]
    }

    private fun awaitBoth(wanted: Boolean, phase: String) {
        val expected = VpnPolicySmokeState.expected(wanted)
        awaitState(phase, wanted, primaryExpected = expected.report())
    }

    private fun awaitState(
        phase: String,
        wanted: Boolean?,
        primaryExpected: String? = null,
    ) {
        val expectedAttached = wanted == true
        val expectedPreferences = wanted?.let {
            SharedPrimaryPreferences(autoActivation = false, vpnWanted = it)
        }
        val deadline = SystemClock.elapsedRealtime() + SETTLE_TIMEOUT_MS
        var primary: String? = null
        var service: VpnState
        var preferences: SharedPrimaryPreferences?
        var attached: Boolean
        do {
            if (primaryExpected != null) {
                primary = readPrimaryState()
            }
            preferences = companionRuntime.livePrimaryPreferences.value
            service = VpnController.state.value
            attached = isForwarderTunAttachedForSmoke()
            if (wanted == null) {
                assertNotEquals("VPN $phase published a disable intent", false, preferences?.vpnWanted)
            }
            val serviceMatches = if (expectedAttached) service is VpnState.Running else service == VpnState.Stopped
            if (primary == primaryExpected && serviceMatches && attached == expectedAttached &&
                preferences == expectedPreferences
            ) return
            Thread.sleep(POLL_INTERVAL_MS)
        } while (SystemClock.elapsedRealtime() < deadline)

        throw AssertionError(
            "VPN $phase expected Primary=$primaryExpected, preferences=$expectedPreferences " +
                "and TUN attached=$expectedAttached. " +
                (if (primary != null) "$primarySide $primary. " else "") +
                "$companionSide service=$service preferences=$preferences attached=$attached.",
        )
    }

    private fun readPrimaryState(): String = checkNotNull(requestPrimary(VpnPolicySmokeReceiver.READ)) {
        "$primarySide did not report VPN policy and service categories"
    }

    private fun requestPrimary(action: String): String? = requestBroadcast(
        "am broadcast --user $profileUser -a $action -n $component",
        "$primarySide $action",
    )

    private fun requestBroadcast(command: String, probe: String): String? {
        val reply = shell(command)
            .lineSequence().mapNotNull { BROADCAST_RESULT.matchEntire(it.trim()) }.singleOrNull()
        checkNotNull(reply) { "$probe did not return an ordered result" }
        val status = reply.groupValues[1].toInt()
        val report = reply.groups[2]?.value
        check(status == Activity.RESULT_OK) { "$probe was rejected ($status, ${report ?: "no category"})" }
        return report
    }

    private companion object {
        const val POLL_INTERVAL_MS = 250L
        const val SETTLE_TIMEOUT_MS = 25_000L
        const val TRAFFIC_PACKAGE = "app.tekit.test"
        const val TRAFFIC_ACTION = "app.tekit.test.CHECK_VPN_TRAFFIC"
        const val TRAFFIC_COMPONENT = "$TRAFFIC_PACKAGE/app.tekit.sharing.VpnTrafficReceiver"
        const val VPN_DIALOGS = "com.android.vpndialogs"
        val INSTALLED_BASE = Regex("""/data/app/app\.tekit-[A-Za-z0-9_-]+={0,2}/base\.apk""")
        val BROADCAST_RESULT = Regex("""Broadcast completed: result=(-?\d+)(?:, data="([a-zA-Z0-9_= -]+)")?""")
        val TRAFFIC_RESULT = Regex("""uid=(\d+) iface=(tun\d+)""")
    }
}

internal fun assertOwnerlessCompanion(app: Context) {
    val policy = checkNotNull(app.getSystemService(DevicePolicyManager::class.java))
    assertFalse(policy.isDeviceOwnerApp(app.packageName))
    assertFalse(policy.isProfileOwnerApp(app.packageName))
    assertFalse(policy.isAdminActive(ComponentName(app, PrimaryAdminReceiver::class.java)))
}
