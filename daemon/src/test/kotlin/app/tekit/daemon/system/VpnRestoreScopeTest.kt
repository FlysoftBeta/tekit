package app.tekit.daemon.system

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VpnRestoreScopeTest {
    @Test
    fun aMainTargetSelectsTheTargetServicesAndAppUid() {
        var lookupCalled = false

        val scope = selectVpnRestoreScope(
            targetUserId = Endpoints.USER_ID,
            targetSettings = "target-settings",
            targetPackages = "target-packages",
            targetAppUid = 10101,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            companionAppUid = 10202,
            mainAppUid = {
                lookupCalled = true
                10303
            },
        )

        assertEquals("target-settings", scope.settings)
        assertEquals("target-packages", scope.packages)
        assertEquals(10101, scope.appUid)
        assertFalse(lookupCalled)
    }

    @Test
    fun aManagedTargetSelectsTheMainServicesAndTheCompanionUid() {
        var lookupCalled = false

        val scope = selectVpnRestoreScope(
            targetUserId = 10,
            targetSettings = "target-settings",
            targetPackages = "target-packages",
            targetAppUid = 10101,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            companionAppUid = 10202,
            mainAppUid = {
                lookupCalled = true
                10303
            },
        )

        assertEquals("main-settings", scope.settings)
        assertEquals("main-packages", scope.packages)
        assertEquals(10202, scope.appUid)
        assertFalse(lookupCalled)
    }

    @Test
    fun aManagedTargetFallsBackToTheMainPackageServiceUid() {
        var lookupCalled = false

        val scope = selectVpnRestoreScope(
            targetUserId = 10,
            targetSettings = "target-settings",
            targetPackages = "target-packages",
            targetAppUid = 10101,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            companionAppUid = null,
            mainAppUid = { packages ->
                lookupCalled = true
                assertEquals("main-packages", packages)
                10303
            },
        )

        assertEquals("main-settings", scope.settings)
        assertEquals("main-packages", scope.packages)
        assertEquals(10303, scope.appUid)
        assertTrue(lookupCalled)
    }

    @Test
    fun aManagedTargetWithoutTheMainPackageOrCompanionHasNoPackagesOrAppUid() {
        var lookupCalled = false

        val scope = selectVpnRestoreScope(
            targetUserId = 10,
            targetSettings = "target-settings",
            targetPackages = "target-packages",
            targetAppUid = 10101,
            mainSettings = "main-settings",
            mainPackages = null,
            companionAppUid = null,
            mainAppUid = {
                lookupCalled = true
                10303
            },
        )

        assertEquals("main-settings", scope.settings)
        assertNull(scope.packages)
        assertNull(scope.appUid)
        assertFalse(lookupCalled)
    }

    @Test
    fun anAbsentMainAppResolvesToNoUid() {
        val scope = selectVpnRestoreScope(
            targetUserId = 10,
            targetSettings = "target-settings",
            targetPackages = "target-packages",
            targetAppUid = 10101,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            companionAppUid = null,
            mainAppUid = {
                throw RpcException(ErrorCode.NOT_FOUND, "package app.tekit is not installed")
            },
        )

        assertEquals("main-settings", scope.settings)
        assertEquals("main-packages", scope.packages)
        assertNull(scope.appUid)
    }

    @Test
    fun otherMainAppLookupFailuresAreNotHidden() {
        try {
            selectVpnRestoreScope(
                targetUserId = 10,
                targetSettings = "target-settings",
                targetPackages = "target-packages",
                targetAppUid = 10101,
                mainSettings = "main-settings",
                mainPackages = "main-packages",
                companionAppUid = null,
                mainAppUid = {
                    throw RpcException(ErrorCode.UNAVAILABLE, "could not read the package uid")
                },
            )
            fail("expected the lookup failure")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        }
    }
}
