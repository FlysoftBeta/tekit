package app.tekit.logs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogTriggerRateTest {
    private val crash = LogTriggerKey(LogReason.KEYWORD, "fatal exception")

    @Test
    fun `the first trigger is allowed`() {
        val rate = LogTriggerRate(intervalMs = 1_000)

        assertTrue(rate.allow(crash, 10_000))
    }

    @Test
    fun `a trigger inside the interval is denied`() {
        val rate = LogTriggerRate(intervalMs = 1_000)
        rate.allow(crash, 10_000)

        assertFalse(rate.allow(crash, 10_999))
    }

    @Test
    fun `a trigger at the interval is allowed`() {
        val rate = LogTriggerRate(intervalMs = 1_000)
        rate.allow(crash, 10_000)

        assertTrue(rate.allow(crash, 11_000))
    }

    @Test
    fun `denied triggers do not extend the interval`() {
        val rate = LogTriggerRate(intervalMs = 1_000)
        rate.allow(crash, 10_000)

        assertFalse(rate.allow(crash, 10_500))
        assertFalse(rate.allow(crash, 10_999))

        assertTrue(rate.allow(crash, 11_000))
    }

    @Test
    fun `different triggers have independent intervals`() {
        val rate = LogTriggerRate(intervalMs = 1_000)
        rate.allow(crash, 10_000)

        assertTrue(rate.allow(LogTriggerKey(LogReason.KEYWORD, "ANR in"), 10_100))
        assertTrue(rate.allow(LogTriggerKey(LogReason.PRESET, "CRASH"), 10_100))
        assertFalse(rate.allow(crash, 10_100))
    }

    @Test
    fun `a clock rollback does not suppress the trigger`() {
        val rate = LogTriggerRate(intervalMs = 1_000)
        rate.allow(crash, 10_000)

        assertTrue(rate.allow(crash, 5_000))
    }

    @Test
    fun `clear forgets the intervals`() {
        val rate = LogTriggerRate(intervalMs = 1_000)
        rate.allow(crash, 10_000)

        rate.clear()

        assertTrue(rate.allow(crash, 10_100))
    }
}
