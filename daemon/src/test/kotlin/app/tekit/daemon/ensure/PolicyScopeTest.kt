package app.tekit.daemon.ensure

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PolicyScopeTest {
    @Test
    fun anAttachedCompanionIsPresentForPermissionReadback() {
        assertTrue(
            mainCompanionPresent(companionAttached = true) { error("unexpected package lookup") },
        )
    }

    @Test
    fun aDetachedCompanionIsPresentWhenThePackageIsInstalled() {
        assertTrue(mainCompanionPresent(companionAttached = false) { 10042 })
    }

    @Test
    fun aMissingPackageWithoutASessionIsAbsentForPermissionReadback() {
        assertFalse(mainCompanionPresent(companionAttached = false) { null })
        assertFalse(
            mainCompanionPresent(companionAttached = false) {
                throw RpcException(ErrorCode.NOT_FOUND, "package app.tekit is not installed")
            },
        )
    }

    @Test
    fun otherLookupFailuresAreNotHidden() {
        try {
            mainCompanionPresent(companionAttached = false) {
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
