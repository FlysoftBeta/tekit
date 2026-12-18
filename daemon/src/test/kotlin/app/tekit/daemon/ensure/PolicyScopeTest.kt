package app.tekit.daemon.ensure

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PolicyScopeTest {
    @Test
    fun theCompanionUidWinsWithoutALookup() {
        var lookupCalled = false

        val uid = mainScopeAppUid(10123) {
            lookupCalled = true
            10124
        }

        assertEquals(10123, uid)
        assertFalse(lookupCalled)
    }

    @Test
    fun anAbsentCompanionFallsBackToTheAppLookup() {
        assertEquals(10042, mainScopeAppUid(null) { 10042 })
    }

    @Test
    fun aMissingPackageResolvesToNull() {
        assertNull(mainScopeAppUid(null) { null })
        assertNull(
            mainScopeAppUid(null) {
                throw RpcException(ErrorCode.NOT_FOUND, "package app.tekit is not installed")
            },
        )
    }

    @Test
    fun otherLookupFailuresAreNotHidden() {
        try {
            mainScopeAppUid(null) {
                throw RpcException(ErrorCode.UNAVAILABLE, "could not read the package uid")
            }
            fail("expected the lookup failure")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        }
    }

    @Test
    fun anInstalledMainAppSatisfiesTheEnsureGate() {
        assertTrue(mainPackageInstalled { 10042 })
    }

    @Test
    fun aMissingMainAppIsTheAbsentInstallationState() {
        assertFalse(mainPackageInstalled { null })
        assertFalse(
            mainPackageInstalled {
                throw RpcException(ErrorCode.NOT_FOUND, "package app.tekit is not installed")
            },
        )
    }

    @Test
    fun anUnreadableMainAppLookupIsNotTreatedAsAnInstall() {
        assertFalse(
            mainPackageInstalled {
                throw RpcException(ErrorCode.UNAVAILABLE, "could not read the package uid")
            },
        )
    }
}
