package app.tekit.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActivationMonitorTest {
    private fun gate(
        allowed: Boolean = true,
        unlocked: Boolean = true,
        phase: ActivationPhase = ActivationPhase.Fresh,
        connected: Boolean = false,
        accessibilityEnabled: Boolean = true,
        keyguardDismissed: Boolean = true,
    ) = ActivationGate(
        allowed = allowed,
        unlocked = unlocked,
        phase = phase,
        connected = connected,
        accessibilityEnabled = accessibilityEnabled,
        keyguardDismissed = keyguardDismissed,
    )

    @Test
    fun `cold start with all gates satisfied activates`() {
        assertEquals(ActivationDecision.PROCEED, decideActivation(gate()))
    }

    @Test
    fun `no activation when the user turned it off`() {
        assertEquals(ActivationDecision.SKIP_DISABLED, decideActivation(gate(allowed = false)))
    }

    @Test
    fun `a daemon that was ever connected is not reactivated`() {
        // teksystemd died while this process stayed alive: the automatic path leaves it alone.
        assertEquals(
            ActivationDecision.SKIP_EVER_CONNECTED,
            decideActivation(gate(phase = ActivationPhase.Seen, connected = false)),
        )
    }

    @Test
    fun `ever-connected outranks every other satisfied gate`() {
        assertEquals(
            ActivationDecision.SKIP_EVER_CONNECTED,
            decideActivation(gate(phase = ActivationPhase.Seen, accessibilityEnabled = true, keyguardDismissed = true)),
        )
    }

    @Test
    fun `an already connected daemon is not activated`() {
        assertEquals(ActivationDecision.SKIP_CONNECTED, decideActivation(gate(connected = true)))
    }

    @Test
    fun `no activation before the user unlocks`() {
        assertEquals(ActivationDecision.SKIP_NOT_UNLOCKED, decideActivation(gate(unlocked = false)))
    }

    @Test
    fun `no activation without the accessibility service`() {
        assertEquals(
            ActivationDecision.SKIP_NO_ACCESSIBILITY,
            decideActivation(gate(accessibilityEnabled = false)),
        )
    }

    @Test
    fun `no activation behind the lock screen`() {
        assertEquals(ActivationDecision.SKIP_LOCKED, decideActivation(gate(keyguardDismissed = false)))
    }

    @Test
    fun `an in-flight activation is not started again`() {
        assertEquals(ActivationDecision.SKIP_IN_FLIGHT, decideActivation(gate(phase = ActivationPhase.Activating)))
    }

    @Test
    fun `only a fresh phase begins an activation`() {
        assertEquals(ActivationPhase.Activating, ActivationPhase.Fresh.begin())
        assertNull(ActivationPhase.Activating.begin())
        assertNull(ActivationPhase.Seen.begin())
    }

    @Test
    fun `a connection during an activation outlives it`() {
        val seen = ActivationPhase.Activating.connected()
        assertEquals(ActivationPhase.Seen, seen)
        assertEquals(ActivationPhase.Seen, seen.settled())
    }

    @Test
    fun `an activation that ends without a connection can start again`() {
        assertEquals(ActivationPhase.Fresh, ActivationPhase.Activating.settled())
    }
}
