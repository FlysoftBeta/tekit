package app.tekit.vpn

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnStartBackoffTest {
    private var now = 0L
    private val backoff = VpnStartBackoff { now }

    @Test
    fun `first ready tick can start after waiting for Core`() {
        repeat(15) {
            assertFalse(backoff.canAttempt(available = false))
            now += VPN_RETRY_MS
        }

        assertTrue(backoff.canAttempt(available = true))
    }

    @Test
    fun `Core loss clears the pending deadline and accumulated delay`() {
        backoff.arm()
        now += VPN_RETRY_MS
        backoff.arm()
        now += 2 * VPN_RETRY_MS
        backoff.arm()
        now += VPN_RETRY_MS
        assertFalse(backoff.canAttempt(available = true))

        assertFalse(backoff.canAttempt(available = false))
        now += VPN_RETRY_MS
        assertTrue(backoff.canAttempt(available = true))
        backoff.arm()
        now += VPN_RETRY_MS
        assertTrue(backoff.canAttempt(available = true))
    }

    @Test
    fun `unsuccessful attempts while Core stays ready back off up to one minute`() {
        for (delay in listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 60_000L)) {
            assertTrue(backoff.canAttempt(available = true))
            backoff.arm()
            now += delay - 1
            assertFalse(backoff.canAttempt(available = true))
            now++
        }
        assertTrue(backoff.canAttempt(available = true))
    }
}
