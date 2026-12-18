package app.tekit

import app.tekit.protocol.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockEntryPolicyTest {
    @Test
    fun primaryShowsTheActualDock() {
        assertEquals(
            DockEntryAction.SHOW_DOCK,
            DockEntryPolicy.action(RuntimeRole.PRIMARY, daemonConnected = false),
        )
        assertEquals(
            DockEntryAction.SHOW_DOCK,
            DockEntryPolicy.action(RuntimeRole.PRIMARY, daemonConnected = true),
        )
    }

    @Test
    fun companionForwardsWithTheDaemonAndWaitsWithoutIt() {
        assertEquals(
            DockEntryAction.FORWARD_TO_PRIMARY,
            DockEntryPolicy.action(RuntimeRole.COMPANION, daemonConnected = true),
        )
        assertEquals(
            DockEntryAction.WAIT_FOR_DAEMON,
            DockEntryPolicy.action(RuntimeRole.COMPANION, daemonConnected = false),
        )
    }

    @Test
    fun unsupportedAndUnknownRolesFinish() {
        assertEquals(
            DockEntryAction.FINISH,
            DockEntryPolicy.action(RuntimeRole.UNSUPPORTED, daemonConnected = true),
        )
        assertEquals(
            DockEntryAction.FINISH,
            DockEntryPolicy.action(null, daemonConnected = true),
        )
    }

    @Test
    fun companionDockWaitIsBounded() {
        assertTrue(DockCompanionWait.hasTimeLeft(0L, attaching = false))
        assertTrue(DockCompanionWait.hasTimeLeft(4_999L, attaching = false))
        assertFalse(DockCompanionWait.hasTimeLeft(5_000L, attaching = false))
    }

    @Test
    fun attachingDaemonGetsALongerBoundedWait() {
        assertEquals(5_000L, DockCompanionWait.timeoutMs(attaching = false))
        assertEquals(60_000L, DockCompanionWait.timeoutMs(attaching = true))
        assertTrue(DockCompanionWait.hasTimeLeft(30_000L, attaching = true))
        assertFalse(DockCompanionWait.hasTimeLeft(60_000L, attaching = true))
    }

    @Test
    fun companionRetriesOnlyAttachRaceFailures() {
        assertTrue(DockCompanionWait.isRetryable(ErrorCode.UNAVAILABLE))
        assertTrue(DockCompanionWait.isRetryable(ErrorCode.DISCONNECTED))
        assertTrue(DockCompanionWait.isRetryable(ErrorCode.PERMISSION_DENIED))
        assertFalse(DockCompanionWait.isRetryable(ErrorCode.BAD_REQUEST))
        assertFalse(DockCompanionWait.isRetryable(ErrorCode.INTERNAL))
        assertFalse(DockCompanionWait.isRetryable(ErrorCode.TIMEOUT))
    }
}
