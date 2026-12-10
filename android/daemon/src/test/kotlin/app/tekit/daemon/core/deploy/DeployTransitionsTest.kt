package app.tekit.daemon.core.deploy

import app.tekit.protocol.DeployInput
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DeployRecord
import app.tekit.protocol.DeployStatus
import app.tekit.protocol.ReleaseManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeployTransitionsTest {
    private val release = ReleaseManifest(32, "0.16.16", "aa", "bb")

    private fun record(id: String, phase: DeployPhase, input: Boolean = true) = DeployRecord(
        deployId = id,
        deploy = if (input) DeployInput(release = release) else null,
        status = DeployStatus(phase, null, 1),
    )

    private val launching = setOf(DeployPhase.LAUNCHING)

    @Test
    fun `advance moves the run it was asked for and keeps the input`() {
        val next = DeployTransitions.advance(record("a", DeployPhase.LAUNCHING), "a", launching, DeployPhase.BOOTING, "x", 5)
        assertEquals(record("a", DeployPhase.LAUNCHING).copy(status = DeployStatus(DeployPhase.BOOTING, "x", 5)), next)
    }

    @Test
    fun `advance never writes over another run even in the same phase`() {
        assertNull(DeployTransitions.advance(record("b", DeployPhase.LAUNCHING), "a", launching, DeployPhase.BOOTING, null, 5))
    }

    @Test
    fun `advance only leaves the phases it owns`() {
        assertNull(DeployTransitions.advance(record("a", DeployPhase.BOOTING), "a", launching, DeployPhase.NETWORK_CHECKED, null, 5))
        assertNull(DeployTransitions.advance(null, "a", launching, DeployPhase.BOOTING, null, 5))
    }

    @Test
    fun `fail records the failure of its own run`() {
        val failed = DeployTransitions.fail(record("a", DeployPhase.INSTALLING), "a", null, "boom", 7)
        assertEquals(DeployStatus(DeployPhase.FAILED, "boom", 7), failed?.status)
        assertEquals("a", failed?.deployId)
    }

    @Test
    fun `fail leaves a replaced run and a moved-on phase alone`() {
        assertNull(DeployTransitions.fail(record("b", DeployPhase.STARTING), "a", null, "boom", 7))
        assertNull(DeployTransitions.fail(record("a", DeployPhase.BOOTING), "a", launching, "boom", 7))
    }

    @Test
    fun `fail writes a failed record when there is none`() {
        val failed = DeployTransitions.fail(null, "a", launching, "boom", 7)
        assertEquals(record("a", DeployPhase.FAILED, input = false).copy(status = DeployStatus(DeployPhase.FAILED, "boom", 7)), failed)
    }

    @Test
    fun `complete clears the input once and keeps the run id`() {
        val completion = DeployTransitions.complete(record("a", DeployPhase.APP_INSTALLED), 9)
        val written = (completion as DeployTransitions.Completion.Write).record
        assertEquals(DeployRecord(DeployRecord.VERSION, "a", null, DeployStatus(DeployPhase.COMPLETE, null, 9)), written)
        assertEquals(DeployTransitions.Completion.AlreadyComplete, DeployTransitions.complete(written, 10))
    }

    @Test
    fun `complete is rejected before the App is installed`() {
        assertEquals(
            DeployTransitions.Completion.Rejected(DeployPhase.INSTALLING),
            DeployTransitions.complete(record("a", DeployPhase.INSTALLING), 9),
        )
    }

    @Test
    fun `adopt replaces the record of another run`() {
        val seed = record("new", DeployPhase.STARTING)
        assertEquals(seed, DeployTransitions.adopt(record("old", DeployPhase.BOOTING), seed))
        assertEquals(seed, DeployTransitions.adopt(null, seed))
    }

    @Test
    fun `adopt does not reset a run it already adopted`() {
        val seed = record("same", DeployPhase.STARTING)
        assertNull(DeployTransitions.adopt(record("same", DeployPhase.BOOTING), seed))
    }
}
