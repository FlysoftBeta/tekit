package app.tekit.permissions

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.vpn.ProfileVpnReadiness
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class VpnPolicyRecoveryTest {
    @Test
    fun localPolicySettlesBeforeConsideringDaemon() = runBlocking {
        var readiness = ProfileVpnReadiness.NEEDS_CONFIGURATION
        val events = mutableListOf<String>()
        val recovery = VpnPolicyRecovery(
            read = {
                events += "read"
                readiness
            },
            readyDaemon = { error("unnecessary daemon lookup") },
            applyLocally = { enabled, _ ->
                events += "local:$enabled"
                readiness = ProfileVpnReadiness.READY
            },
            now = { 0L },
        )

        assertEquals(ProfileVpnReadiness.READY, recovery.reconcile(true, { true }) { events += "initial" })
        assertEquals(listOf("read", "initial", "local:true", "read"), events)
    }

    @Test
    fun unsuccessfulLocalReadbackReachesDaemon() = runBlocking {
        var readiness = ProfileVpnReadiness.NEEDS_CONFIGURATION
        val events = mutableListOf<String>()
        val recovery = VpnPolicyRecovery(
            read = {
                events += "read"
                readiness
            },
            readyDaemon = {
                VpnPolicyRecovery.DaemonPolicy(1) { enabled ->
                    events += "daemon:$enabled"
                    readiness = ProfileVpnReadiness.READY
                }
            },
            applyLocally = { enabled, _ -> events += "local:$enabled" },
            now = { 0L },
        )

        assertEquals(ProfileVpnReadiness.READY, recovery.reconcile(true, { true }) {})
        assertEquals(listOf("read", "local:true", "read", "daemon:true", "read"), events)
    }

    @Test
    fun settledPolicyAndAnotherProviderSkipAllAutomaticWrites() = runBlocking {
        for (readiness in listOf(
            ProfileVpnReadiness.OTHER_PACKAGE,
            ProfileVpnReadiness.READY,
            ProfileVpnReadiness.INACTIVE,
            ProfileVpnReadiness.UNAVAILABLE,
        )) {
            val recovery = VpnPolicyRecovery(
                read = { readiness },
                readyDaemon = { error("unnecessary daemon lookup") },
                applyLocally = { _, _ -> error("unexpected local VPN change") },
            )
            val enabled = readiness != ProfileVpnReadiness.INACTIVE
            assertEquals(readiness, recovery.reconcile(enabled, { true }) {})
        }
    }

    @Test
    fun changedIntentAfterLocalAttemptDoesNotDispatchToDaemon() = runBlocking {
        var current = true
        val readiness = ProfileVpnReadiness.NEEDS_CONFIGURATION
        val recovery = VpnPolicyRecovery(
            read = { readiness },
            readyDaemon = { VpnPolicyRecovery.DaemonPolicy(1) { error("stale daemon request") } },
            applyLocally = { _, _ -> current = false },
            now = { 0L },
        )

        assertEquals(readiness, recovery.reconcile(true, { current }) {})
    }

    @Test
    fun lostDaemonReplyReadsAndroidAndDoesNotSubmitAgainAfterSuccess() = runBlocking {
        var readiness = ProfileVpnReadiness.NEEDS_CLEAR
        var writes = 0
        val failures = mutableListOf<Exception>()
        val recovery = VpnPolicyRecovery(
            read = { readiness },
            readyDaemon = {
                VpnPolicyRecovery.DaemonPolicy(1) { enabled ->
                    assertEquals(false, enabled)
                    writes++
                    readiness = ProfileVpnReadiness.INACTIVE
                    throw RpcException(ErrorCode.TIMEOUT, "reply lost")
                }
            },
            reportFailure = { _, failure -> failures += failure },
            now = { 0L },
        )

        repeat(2) {
            assertEquals(ProfileVpnReadiness.INACTIVE, recovery.reconcile(false, { true }) {})
        }
        assertEquals(1, writes)
        assertEquals(ErrorCode.TIMEOUT, (failures.single() as RpcException).code)
    }

    @Test
    fun timeoutWithoutSettledPolicyWaitsBeforeAnIdempotentRetry() = runBlocking {
        var now = 0L
        var calls = 0
        var readiness = ProfileVpnReadiness.NEEDS_AUTHORIZATION
        val recovery = VpnPolicyRecovery(
            read = { readiness },
            readyDaemon = {
                VpnPolicyRecovery.DaemonPolicy(1) {
                    calls++
                    if (calls == 1) throw RpcException(ErrorCode.TIMEOUT, "reply lost")
                    readiness = ProfileVpnReadiness.READY
                }
            },
            reportFailure = { _, _ -> },
            now = { now },
        )

        repeat(2) {
            assertEquals(ProfileVpnReadiness.NEEDS_AUTHORIZATION, recovery.reconcile(true, { true }) {})
        }
        assertEquals(1, calls)
        now = 5_000L
        assertEquals(ProfileVpnReadiness.READY, recovery.reconcile(true, { true }) {})
        assertEquals(2, calls)
    }

    @Test
    fun permissionDeniedWaitsForReplacementWithoutRepeatedErrors() = runBlocking {
        var generation = 1L
        var calls = 0
        var now = 0L
        val failures = mutableListOf<Exception>()
        val recovery = VpnPolicyRecovery(
            read = { ProfileVpnReadiness.NEEDS_CONFIGURATION },
            readyDaemon = {
                VpnPolicyRecovery.DaemonPolicy(generation) {
                    calls++
                    if (generation == 1L) throw RpcException(ErrorCode.PERMISSION_DENIED, "unsupported")
                }
            },
            reportFailure = { _, failure -> failures += failure },
            now = { now },
        )

        recovery.reconcile(true, { true }) {}
        recovery.reconcile(true, { true }) {}
        assertEquals(1, calls)
        now = 5_000L
        recovery.reconcile(true, { true }) {}
        assertEquals(2, calls)
        now = 60_000L
        recovery.reconcile(true, { true }) {}
        assertEquals(2, calls)
        assertEquals(1, failures.size)
        generation++
        recovery.reconcile(true, { true }) {}
        assertEquals(3, calls)
    }
}
