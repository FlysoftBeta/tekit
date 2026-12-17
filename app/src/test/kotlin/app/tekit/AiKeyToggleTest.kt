package app.tekit

import app.tekit.AiKeyToggle.Action
import app.tekit.state.AiKeyConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class AiKeyToggleTest {
    @Test
    fun `a short press keeps the vendor behaviour`() {
        assertEquals(Action.NONE, AiKeyToggle.action(0))
        assertEquals(Action.NONE, AiKeyToggle.action(1_999))
    }

    @Test
    fun `a hold inside the unlock range unlocks the assistant`() {
        assertEquals(Action.UNLOCK, AiKeyToggle.action(60_000))
        assertEquals(Action.UNLOCK, AiKeyToggle.action(600_000))
    }

    @Test
    fun `a hold outside the unlock range locks the assistant`() {
        assertEquals(Action.LOCK, AiKeyToggle.action(2_000))
        assertEquals(Action.LOCK, AiKeyToggle.action(59_999))
        assertEquals(Action.LOCK, AiKeyToggle.action(600_001))
    }

    @Test
    fun `configured thresholds move both edges`() {
        val config = AiKeyConfig(ignoreSeconds = 3, unlockMinSeconds = 5, unlockMaxSeconds = 10)

        assertEquals(Action.NONE, AiKeyToggle.action(2_999, config))
        assertEquals(Action.LOCK, AiKeyToggle.action(3_000, config))
        assertEquals(Action.LOCK, AiKeyToggle.action(4_999, config))
        assertEquals(Action.UNLOCK, AiKeyToggle.action(5_000, config))
        assertEquals(Action.UNLOCK, AiKeyToggle.action(10_000, config))
        assertEquals(Action.LOCK, AiKeyToggle.action(10_001, config))
    }
}
