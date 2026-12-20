package app.tekit.daemon.ensure

import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertEquals(ACCESSIBILITY_DISABLED, snapshot)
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
        assertEquals(ACCESSIBILITY_DISABLED, snapshot)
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
    fun aDockOptInAssignsTheAssistantOnceCompanionIsInstalled() {
        var installed = false
        var assistant: String? = "com.example.other/.Assistant"
        val writes = mutableListOf<String?>()
        val ensurer = AssistantEnsurer(
            read = { assistant },
            write = { value ->
                writes += value
                assistant = value
            },
        )
        val engine = engine(ensurer, installed = { installed })

        engine.apply(policy(autoActivation = false).copy(dockAssistant = true))
        assertTrue(writes.isEmpty())

        installed = true
        engine.repair()
        engine.repair()

        assertEquals(listOf<String?>(EnsureTargets.ASSISTANT_COMPONENT), writes)
    }

    @Test
    fun theDefaultDockPreferenceClearsTekitAssignments() {
        for (assistant in listOf(
            EnsureTargets.ASSISTANT_COMPONENT,
            "${Endpoints.APP_PACKAGE}/.DockActivity",
        )) {
            val writes = mutableListOf<String?>()
            val ensurer = AssistantEnsurer(read = { assistant }, write = { writes += it })

            engine(ensurer, installed = { true }).apply(policy(autoActivation = false))

            assertEquals(listOf<String?>(null), writes)
        }
    }

    @Test
    fun theDefaultDockPreferencePreservesOtherAssistantSelections() {
        for (assistant in listOf(null, "com.example.other/.Assistant", "${Endpoints.APP_PACKAGE}/.Other")) {
            val writes = mutableListOf<String?>()
            val ensurer = AssistantEnsurer(read = { assistant }, write = { writes += it })

            engine(ensurer, installed = { true }).apply(policy(autoActivation = false))

            assertTrue("Unexpected write for assistant $assistant", writes.isEmpty())
        }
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

    @Test
    fun setupReconcilesWhileTheLoopIsPausedAndRestartsForTheSamePrimary() {
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { true })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policy = policy(autoActivation = true)
        try {
            engine.record(policy)
            engine.stopForSetup { true }

            assertEquals(policy, engine.reconcileSetup())
            assertEquals(listOf(policy), ensurer.policies)
            assertFalse(engine.isRunning)

            engine.restartAfterSetup(scope)
            assertTrue(engine.isRunning)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    @Test
    fun aReplacementPrimaryNeedsItsOwnPolicyPushAfterInterruptedSetup() {
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = { true })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val requestingPrimary = Any()
        var primary = requestingPrimary
        val replacementPolicy = policy(autoActivation = false)
        try {
            engine.record(policy(autoActivation = true))
            engine.stopForSetup { primary === requestingPrimary }
            primary = Any()

            assertNull(engine.reconcileSetup())
            engine.restartAfterSetup(scope)
            assertFalse(engine.isRunning)
            assertTrue(ensurer.policies.isEmpty())

            engine.apply(replacementPolicy)
            assertEquals(listOf(replacementPolicy), ensurer.policies)
            engine.start(scope)
            assertTrue(engine.isRunning)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    @Test
    fun setupSkipsItsPolicyAndRestartIfThePrimaryDetachesDuringThePackageLookup() {
        var attached = true
        val ensurer = RecordingEnsurer()
        val engine = engine(ensurer, installed = {
            attached = false
            true
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            engine.record(policy(autoActivation = true))
            engine.stopForSetup { attached }

            engine.restartAfterSetup(scope)
            assertFalse(engine.isRunning)
            assertNull(engine.reconcileSetup())
            assertTrue(ensurer.policies.isEmpty())
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    private fun engine(ensurer: Ensurer, installed: () -> Boolean): EnsureEngine =
        EnsureEngine(
            ensurers = listOf(ensurer),
            readSnapshot = { ACCESSIBILITY_DISABLED },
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
        val ACCESSIBILITY_DISABLED = PermissionSnapshot(accessibility = false)
    }
}
