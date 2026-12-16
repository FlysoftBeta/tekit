package app.tekit.daemon

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionOwnerAccessTest {
    @Test
    fun onlyThePrimaryWithAnAttachedCompanionResolvesOwners() {
        assertTrue(
            SessionAccess.allowsCompanionOwnerLookup(CallerRole.PRIMARY, companionAttached = true),
        )
        assertFalse(
            SessionAccess.allowsCompanionOwnerLookup(CallerRole.PRIMARY, companionAttached = false),
        )
        assertFalse(
            SessionAccess.allowsCompanionOwnerLookup(CallerRole.COMPANION, companionAttached = true),
        )
        assertFalse(
            SessionAccess.allowsCompanionOwnerLookup(
                CallerRole.COMPANION,
                companionAttached = false,
            ),
        )
        assertFalse(SessionAccess.allowsCompanionOwnerLookup(null, companionAttached = true))
        assertFalse(SessionAccess.allowsCompanionOwnerLookup(null, companionAttached = false))
    }
}
