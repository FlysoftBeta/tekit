package app.tekit.daemon

import app.tekit.protocol.Methods
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionAccessTest {
    @Test
    fun resolvesThePrimarySessionByItsUid() {
        assertEquals(CallerRole.PRIMARY, SessionAccess.role(10101, 10101, null))
        assertEquals(CallerRole.PRIMARY, SessionAccess.role(10101, 10101, 10100))
    }

    @Test
    fun resolvesTheCompanionSessionByItsUid() {
        assertEquals(CallerRole.COMPANION, SessionAccess.role(10100, 10101, 10100))
        assertEquals(CallerRole.COMPANION, SessionAccess.role(10100, null, 10100))
    }

    @Test
    fun rejectsAnUnknownCaller() {
        assertNull(SessionAccess.role(10102, 10101, 10100))
        assertNull(SessionAccess.role(10101, null, 10100))
        assertNull(SessionAccess.role(10100, 10101, null))
        assertNull(SessionAccess.role(10101, null, null))
    }

    @Test
    fun rejectsACallerThatMatchesBothSessions() {
        assertNull(SessionAccess.role(10100, 10100, 10100))
    }

    @Test
    fun companionDetachLeavesThePrimarySessionReachable() {
        assertEquals(CallerRole.COMPANION, SessionAccess.role(10100, 10101, 10100))

        assertEquals(CallerRole.PRIMARY, SessionAccess.role(10101, 10101, null))
        assertNull(SessionAccess.role(10100, 10101, null))
    }

    @Test
    fun primaryMayDispatchItsOwnMethods() {
        assertTrue(SessionAccess.allows(CallerRole.PRIMARY, Methods.SystemHello.name))
        assertTrue(SessionAccess.allows(CallerRole.PRIMARY, Methods.SystemStartActivity.name))
        assertTrue(SessionAccess.allows(CallerRole.PRIMARY, Methods.SystemStop.name))
        assertTrue(SessionAccess.allows(CallerRole.PRIMARY, Methods.MdmInstall.name))
        assertTrue(SessionAccess.allows(CallerRole.PRIMARY, Methods.ProfileVpnPolicy.name))
        assertFalse(SessionAccess.allows(CallerRole.PRIMARY, Methods.MainUserVpnPolicy.name))
        assertTrue(SessionAccess.allows(CallerRole.PRIMARY, "unknown.method"))
    }

    @Test
    fun companionMayCallLifecycleQueriesAndMainUserVpnPolicy() {
        assertTrue(SessionAccess.allows(CallerRole.COMPANION, Methods.SystemHello.name))
        assertTrue(SessionAccess.allows(CallerRole.COMPANION, Methods.SystemStatus.name))
        assertTrue(SessionAccess.allows(CallerRole.COMPANION, Methods.MainUserVpnPolicy.name))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, Methods.ProfileVpnPolicy.name))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, "dock.open"))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, Methods.SystemStartActivity.name))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, Methods.SystemStop.name))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, Methods.SystemPolicy.name))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, Methods.MdmInstall.name))
        assertFalse(SessionAccess.allows(CallerRole.COMPANION, "unknown.method"))
    }
}
