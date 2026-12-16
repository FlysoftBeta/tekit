package app.tekit.daemon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionTunAccessTest {
    @Test
    fun theCompanionOffersAndThePrimaryTakes() {
        assertTrue(SessionAccess.allowsCompanionTunOffer(CallerRole.COMPANION))
        assertFalse(SessionAccess.allowsCompanionTunOffer(CallerRole.PRIMARY))
        assertTrue(SessionAccess.allowsCompanionTunTake(CallerRole.PRIMARY))
        assertFalse(SessionAccess.allowsCompanionTunTake(CallerRole.COMPANION))
    }

    @Test
    fun eitherRoleWithdraws() {
        assertTrue(SessionAccess.allowsCompanionTunWithdraw(CallerRole.PRIMARY))
        assertTrue(SessionAccess.allowsCompanionTunWithdraw(CallerRole.COMPANION))
    }

    @Test
    fun noRoleAllowsAnyCompanionTunCall() {
        for (rule in companionTunRules) {
            assertFalse(rule(null))
        }
    }

    @Test
    fun anUnknownAmbiguousOrUnattachedCallerHasNoRole() {
        val unknown = SessionAccess.role(10102, 10101, 10100)
        val sameUid = SessionAccess.role(10101, 10101, 10101)
        val primaryUnattached = SessionAccess.role(10101, null, 10100)
        val companionUnattached = SessionAccess.role(10100, 10101, null)
        val noSessions = SessionAccess.role(10101, null, null)

        assertNull(unknown)
        assertNull(sameUid)
        assertNull(primaryUnattached)
        assertNull(companionUnattached)
        assertNull(noSessions)
        for (role in listOf(unknown, sameUid, primaryUnattached, companionUnattached, noSessions)) {
            for (rule in companionTunRules) {
                assertFalse(rule(role))
            }
        }
    }

    private companion object {
        val companionTunRules: List<(CallerRole?) -> Boolean> = listOf(
            { role -> SessionAccess.allowsCompanionTunOffer(role) },
            { role -> SessionAccess.allowsCompanionTunTake(role) },
            { role -> SessionAccess.allowsCompanionTunWithdraw(role) },
        )
    }
}
