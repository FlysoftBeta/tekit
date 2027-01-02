package app.tekit.focus

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusRecordTest {
    private val session = FocusSession(FocusIntent.Study, 1_000L, 20 * MINUTE_MS + 1_000L, 20)
    private val lease = FocusLease(session, 30 * MINUTE_MS, boot = 2)
    private val record = FocusRecord(lease = lease, sessions = listOf(session))

    @Test
    fun leaseIsSharedUntilItsElapsedDeadline() {
        assertEquals(lease, record.active(lease.deadline - 1, boot = 2))
        assertNull(record.active(lease.deadline, boot = 2))
        assertNull(record.active(lease.deadline - 1, boot = 3))
    }

    @Test
    fun legacySettingsKeepAppSelections() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString<FocusRecord>("""{"enabled":false,"selected":["org.example.app"]}""")
        assertEquals(setOf("org.example.app"), legacy.selected)
    }

    @Test
    fun legacyLeasePromptsAtFutureExpiry() {
        val migrated = record.withExpiryNotifications(lease.deadline - 1, boot = 2)
        assertEquals(lease.copy(notifyOnExpiry = true), migrated.lease)
        assertEquals(migrated, migrated.withExpiryNotifications(lease.deadline, boot = 2))
        val expiredLegacy = record.withExpiryNotifications(lease.deadline, boot = 2)
        assertNull(expiredLegacy.lease)
        assertEquals(record.sessions, expiredLegacy.sessions)
    }

    @Test
    fun extensionAddsToTheDeadlineAndUpdatesTheSameSession() {
        val now = lease.deadline - MINUTE_MS
        val extended = record.extend(now, boot = 2, expectedDeadline = lease.deadline, minutes = 10)
        val longer = session.copy(end = session.end + 10 * MINUTE_MS, plannedMinutes = 30)
        assertEquals(listOf(longer), extended.sessions)
        assertEquals(lease.copy(session = longer, deadline = lease.deadline + 10 * MINUTE_MS), extended.lease)
        assertEquals(record, record.extend(lease.deadline, boot = 2, expectedDeadline = lease.deadline, minutes = 10))
        assertEquals(extended, extended.extend(now, boot = 2, expectedDeadline = lease.deadline, minutes = 10))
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
