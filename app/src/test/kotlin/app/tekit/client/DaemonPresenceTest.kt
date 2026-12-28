package app.tekit.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonPresenceTest {
    @Test
    fun onlyARefusedConnectProvesThatNoDaemonExists() {
        assertEquals(DaemonPresence.ABSENT, DaemonPresence.of("Connection refused"))
        assertEquals(DaemonPresence.PRESENT, DaemonPresence.of("Permission denied"))
        assertEquals(DaemonPresence.UNKNOWN, DaemonPresence.of("Try again"))
        assertEquals(DaemonPresence.UNKNOWN, DaemonPresence.of(null))
    }

    @Test
    fun activationRequiresThreeSecondsOfContinuousAbsence() {
        val absence = DaemonAbsenceConfirmation()

        assertFalse(absence.isConfirmed(DaemonPresence.ABSENT, 1_000L))
        assertFalse(absence.isConfirmed(DaemonPresence.ABSENT, 3_999L))
        assertTrue(absence.isConfirmed(DaemonPresence.ABSENT, 4_000L))
    }

    @Test
    fun presenceOrUncertaintyRestartsTheAbsenceWindow() {
        for (interruption in listOf(DaemonPresence.PRESENT, DaemonPresence.UNKNOWN)) {
            val absence = DaemonAbsenceConfirmation()

            assertFalse(absence.isConfirmed(DaemonPresence.ABSENT, 1_000L))
            assertFalse(absence.isConfirmed(interruption, 2_000L))
            assertFalse(absence.isConfirmed(DaemonPresence.ABSENT, 4_000L))
            assertTrue(absence.isConfirmed(DaemonPresence.ABSENT, 7_000L))
        }
    }
}
