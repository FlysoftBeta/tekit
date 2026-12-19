package app.tekit.daemon.ensure

import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.PermissionSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnsureGateTest {
    @Test
    fun aPolicyBeforeTheMainCompanionIsInstalledIsOnlyRecorded() {
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { false })
        val policy = policy(autoActivation = true)

        val snapshot = engine.apply(policy)

        assertTrue(ensurer.policies.isEmpty())
        assertEquals(policy, engine.currentPolicy())
        assertEquals(NOTHING_SET, snapshot)
    }

    @Test
    fun aPolicyWritesOnceTheMainCompanionIsInstalled() {
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { true })
        val policy = policy(autoActivation = true)

        engine.apply(policy)

        assertEquals(listOf(policy), ensurer.policies)
    }

    @Test
    fun aRepairBeforeTheMainCompanionIsInstalledOnlyReadsTheSnapshot() {
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { false })
        engine.record(policy(autoActivation = true))

        val snapshot = engine.repair()

        assertTrue(ensurer.policies.isEmpty())
        assertEquals(NOTHING_SET, snapshot)
    }

    @Test
    fun aRepairWritesWhenTheMainCompanionIsInstalled() {
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { true })
        val policy = policy(autoActivation = true)
        engine.record(policy)

        engine.repair()

        assertEquals(listOf(policy), ensurer.policies)
    }

    @Test
    fun aPolicyAfterTheMainCompanionIsRemovedDoesNotWrite() {
        var installed = true
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { installed })
        engine.apply(policy(autoActivation = true))
        assertEquals(1, ensurer.policies.size)

        installed = false
        engine.apply(policy(autoActivation = false))
        engine.repair()

        assertEquals(1, ensurer.policies.size)
    }

    @Test
    fun theLoopDoesNotStartWhileTheMainCompanionIsAbsent() {
        var installed = false
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { installed })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            engine.start(scope)
            assertFalse(engine.isRunning)

            installed = true
            engine.record(policy(autoActivation = true))
            engine.start(scope)
            assertTrue(engine.isRunning)
        } finally {
            engine.stop()
            scope.cancel()
        }
        assertFalse(engine.isRunning)
    }

    @Test
    fun aStoppedLoopDoesNotRestartWhileTheMainCompanionIsAbsent() {
        var installed = true
        val engine = engine(RecordingEnsurer(), installed = { installed })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            engine.start(scope)
            engine.stop()

            installed = false
            engine.restart(scope)

            assertFalse(engine.isRunning)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    private fun engine(ensurer: Ensurer, installed: () -> Boolean): EnsureEngine =
        EnsureEngine(
            ensurers = listOf(ensurer),
            readSnapshot = { NOTHING_SET },
            installed = installed,
        )

    private fun policy(autoActivation: Boolean): DevicePolicy = DevicePolicy(
        usbDebugging = false,
        allowDocumentsUi = false,
        allowBluetooth = false,
        autoActivation = autoActivation,
        alwaysRunApps = emptyList(),
    )

    private class RecordingEnsurer : Ensurer {
        val policies = mutableListOf<DevicePolicy>()
        override val id = "recording"

        override fun apply(policy: DevicePolicy) {
            policies += policy
        }
    }

    private companion object {
        val NOTHING_SET = PermissionSnapshot(
            accessibility = false,
            vpnAppOp = false,
            alwaysOnVpn = false,
            lockdown = false,
        )
    }
}
