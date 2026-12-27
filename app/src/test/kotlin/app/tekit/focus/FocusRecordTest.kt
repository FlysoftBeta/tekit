package app.tekit.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusRecordTest {
    private val session = FocusSession(FocusIntent.Study, 1_000L, 20 * MINUTE_MS + 1_000L, 20)
    private val lease = FocusLease(session, 30 * MINUTE_MS, boot = 2)
    private val record = FocusRecord(enabled = true, lease = lease, sessions = listOf(session))

    @Test
    fun leaseIsSharedUntilItsElapsedDeadline() {
        assertEquals(lease, record.active(lease.deadline - 1, boot = 2))
        assertNull(record.active(lease.deadline, boot = 2))
        assertNull(record.active(lease.deadline - 1, boot = 3))
        assertNull(record.copy(enabled = false).active(lease.deadline - 1, boot = 2))
    }

    @Test
    fun rebootEndsAnUnfinishedLeaseAtTheBootTime() {
        val bootWall = session.start + 5 * MINUTE_MS
        val restored = record.afterBoot(3, bootWall)
        assertNull(restored.lease)
        assertEquals(bootWall, restored.sessions.single().end)
        assertEquals(record, record.afterBoot(2, bootWall))
    }

    @Test
    fun sessionAndUsageIntervalsAreClippedAtReportBoundaries() {
        assertEquals(30L, overlap(20, 70, 30, 60))
        assertEquals(0L, overlap(20, 30, 30, 60))
        assertEquals(0L, overlap(65, 70, 30, 60))
    }
}
