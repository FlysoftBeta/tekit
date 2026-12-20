package app.tekit.sharing

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import app.tekit.ManagementAuthority
import app.tekit.companion.CompanionRuntime
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints
import app.tekit.sharing.testfixture.VPN_OWNER_SMOKE_ADDRESS
import app.tekit.sharing.testfixture.VPN_OWNER_SMOKE_TIMEOUT_MS
import app.tekit.sharing.testfixture.VpnOwnerSmokeResult
import app.tekit.sharing.testfixture.VpnPolicySmokeReceiver
import app.tekit.sharing.testfixture.VpnPolicySmokeState
import app.tekit.sharing.testfixture.hasVpnSmokeProfileOwner
import app.tekit.sharing.testfixture.isVpnPolicySmokeEmulator
import app.tekit.sharing.testfixture.readVpnPolicySmokeState
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.TekitVpnService
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.isForwarderTunAttachedForSmoke
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertTrue("$companionSide requires its test Profile Owner", hasVpnSmokeProfileOwner(app) &&
            ManagementAuthority(app).companionAllowed())
        awaitBoth(wanted = false, phase = "before start")
        assertSavedPreference(false)

        withVpnDisable {
            startBoth()
            assertSavedPreference(true)
            whileRunning()
        }
        assertSavedPreference(false)
    }

    fun prepareForCompanionRestart(saveCheckpoint: () -> Unit) {
        awaitBoth(wanted = false, phase = "before preparing for Companion restart")
        withVpnDisable(disableOnSuccess = false) {
            startBoth()
            saveCheckpoint()
        }
    }

    private fun startBoth() {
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
        val expected = VpnPolicySmokeState(
            wanted = null,
            readiness = ProfileVpnReadiness.READY,
            service = "Stopped",
            connected = false,
        )
        awaitState(phase, expected, expectedAttached = false)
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
        awaitState(phase, VpnPolicySmokeState.expected(true), expectedAttached = true)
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
        awaitState(phase, expected, expectedAttached = wanted, primaryExpected = expected.report())
    }

    private fun awaitState(
        phase: String,
        expected: VpnPolicySmokeState,
        expectedAttached: Boolean,
        primaryExpected: String? = null,
    ) {
        val expectedPreferences = expected.wanted?.let { wanted ->
            SharedPrimaryPreferences(autoActivation = false, vpnWanted = wanted)
        }
        val deadline = SystemClock.elapsedRealtime() + SETTLE_TIMEOUT_MS
        var primary: String? = null
        var companion: VpnPolicySmokeState
        var preferences: SharedPrimaryPreferences?
        var attached: Boolean
        do {
            if (primaryExpected != null) {
                primary = readPrimaryState()
            }
            preferences = companionRuntime.livePrimaryPreferences.value
            companion = readVpnPolicySmokeState(app, preferences?.vpnWanted)
            attached = isForwarderTunAttachedForSmoke()
            if (expected.wanted == null) {
                assertNotEquals("VPN $phase published a disable intent", false, companion.wanted)
            }
            if (primary == primaryExpected && companion == expected && attached == expectedAttached &&
                preferences == expectedPreferences
            ) return
            Thread.sleep(POLL_INTERVAL_MS)
        } while (SystemClock.elapsedRealtime() < deadline)

        throw AssertionError(
            "VPN $phase expected ${expected.report()}, preferences=$expectedPreferences " +
                "and TUN attached=$expectedAttached. " +
                (if (primary != null) "$primarySide $primary. " else "") +
                "$companionSide ${companion.report()} preferences=$preferences attached=$attached.",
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
        val BROADCAST_RESULT = Regex("""Broadcast completed: result=(-?\d+)(?:, data="([a-zA-Z0-9_= -]+)")?""")
        val TRAFFIC_RESULT = Regex("""uid=(\d+) iface=(tun\d+)""")
    }
}
