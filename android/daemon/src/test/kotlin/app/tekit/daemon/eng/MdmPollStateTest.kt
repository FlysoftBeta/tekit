package app.tekit.daemon.eng

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MdmPollStateTest {
    @Test
    fun `the first poll only establishes the baseline`() {
        val poll = MdmPollState()
        assertFalse(poll.changed(stats(100, 10)))
        poll.restored(stats(100, 10))
    }

    @Test
    fun `identical statistics do not trigger a restore`() {
        val poll = MdmPollState()
        poll.restored(stats(100, 10))
        assertFalse(poll.changed(stats(100, 10)))
    }

    @Test
    fun `changed statistics trigger a restore`() {
        val poll = MdmPollState()
        poll.restored(stats(100, 10))
        assertTrue(poll.changed(stats(101, 10)))
        assertTrue(poll.changed(stats(101, 11)))
    }

    @Test
    fun `a failed restore is retried with the same statistics`() {
        val poll = MdmPollState()
        poll.restored(stats(100, 10))
        val changed = stats(101, 11)
        assertTrue(poll.changed(changed))
        // The upsert failed, so restored() was not called.
        assertTrue(poll.changed(changed))
    }

    @Test
    fun `a restore makes the statistics of the own write the new baseline`() {
        val poll = MdmPollState()
        poll.restored(stats(100, 10))
        val changed = stats(101, 11)
        assertTrue(poll.changed(changed))
        poll.restored(changed)
        assertFalse(poll.changed(stats(101, 11)))
    }

    private fun stats(store: Long, service: Long): Map<String, MdmFileStat> = mapOf(
        "com.iflytek.mdmstore" to MdmFileStat(store, 1),
        "com.iflytek.mdmservice" to MdmFileStat(service, 2),
    )
}
