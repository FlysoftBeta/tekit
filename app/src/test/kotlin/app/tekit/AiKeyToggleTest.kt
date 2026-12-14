package app.tekit

import app.tekit.AiKeyToggle.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class AiKeyToggleTest {
    @Test
    fun `a short press keeps the vendor behaviour`() {
        assertEquals(Action.NONE, AiKeyToggle.action(0))
        assertEquals(Action.NONE, AiKeyToggle.action(1_999))
    }

    @Test
    fun `a hold from two seconds to under a minute disables the assistant`() {
        assertEquals(Action.DISABLE, AiKeyToggle.action(2_000))
        assertEquals(Action.DISABLE, AiKeyToggle.action(59_999))
    }

    @Test
    fun `a minute long hold enables the assistant`() {
        assertEquals(Action.ENABLE, AiKeyToggle.action(60_000))
        assertEquals(Action.ENABLE, AiKeyToggle.action(120_000))
    }
}
