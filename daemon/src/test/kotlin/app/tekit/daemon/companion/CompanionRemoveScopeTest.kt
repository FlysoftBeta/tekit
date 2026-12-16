package app.tekit.daemon.companion

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CompanionRemoveScopeTest {
    @Test
    fun aMainTargetSelectsTheMainResourcesAndTheMainTargetEngine() {
        var lookupCalled = false

        val scope = selectCompanionRemoveScope(
            targetUserId = Endpoints.USER_ID,
            targetAppUid = 10101,
            companionAppUid = 10202,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            mainInstaller = "main-installer",
            mainDisplay = "main-display",
            targetEnsureEngine = "target-engine",
            mainEnsureEngine = "main-engine",
            mainAppUid = {
                lookupCalled = true
                10303
            },
        )

        assertEquals("main-settings", scope.settings)
        assertEquals("main-packages", scope.packages)
        assertEquals("main-installer", scope.installer)
        assertEquals("main-display", scope.display)
        assertEquals("target-engine", scope.ensureEngine)
        assertEquals(10101, scope.appUid)
        assertFalse(lookupCalled)
    }

    @Test
    fun aManagedTargetSelectsTheMainResourcesAndTheMainEngine() {
        var lookupCalled = false

        val scope = selectCompanionRemoveScope(
            targetUserId = 10,
            targetAppUid = 10101,
            companionAppUid = 10202,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            mainInstaller = "main-installer",
            mainDisplay = "main-display",
            targetEnsureEngine = "target-engine",
            mainEnsureEngine = "main-engine",
            mainAppUid = {
                lookupCalled = true
                10303
            },
        )

        assertEquals("main-settings", scope.settings)
        assertEquals("main-packages", scope.packages)
        assertEquals("main-installer", scope.installer)
        assertEquals("main-display", scope.display)
        assertEquals("main-engine", scope.ensureEngine)
        assertEquals(10202, scope.appUid)
        assertFalse(lookupCalled)
    }

    @Test
    fun aManagedTargetWithoutACompanionFallsBackToTheMainPackageService() {
        var lookupCalled = false

        val scope = selectCompanionRemoveScope(
            targetUserId = 10,
            targetAppUid = 10101,
            companionAppUid = null,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            mainInstaller = "main-installer",
            mainDisplay = "main-display",
            targetEnsureEngine = "target-engine",
            mainEnsureEngine = "main-engine",
            mainAppUid = { packages ->
                lookupCalled = true
                assertEquals("main-packages", packages)
                10303
            },
        )

        assertEquals("main-packages", scope.packages)
        assertEquals("main-installer", scope.installer)
        assertEquals(10303, scope.appUid)
        assertTrue(lookupCalled)
    }

    @Test
    fun anAbsentMainAppLeavesNoAppUidButKeepsTheMainServices() {
        val scope = selectCompanionRemoveScope(
            targetUserId = 10,
            targetAppUid = 10101,
            companionAppUid = null,
            mainSettings = "main-settings",
            mainPackages = "main-packages",
            mainInstaller = "main-installer",
            mainDisplay = "main-display",
            targetEnsureEngine = "target-engine",
            mainEnsureEngine = "main-engine",
            mainAppUid = {
                throw RpcException(ErrorCode.NOT_FOUND, "package app.tekit is not installed")
            },
        )

        assertEquals("main-settings", scope.settings)
        assertEquals("main-packages", scope.packages)
        assertEquals("main-installer", scope.installer)
        assertEquals("main-display", scope.display)
        assertNull(scope.appUid)
    }

    @Test
    fun otherMainAppLookupFailuresAreNotHidden() {
        try {
            selectCompanionRemoveScope(
                targetUserId = 10,
                targetAppUid = 10101,
                companionAppUid = null,
                mainSettings = "main-settings",
                mainPackages = "main-packages",
                mainInstaller = "main-installer",
                mainDisplay = "main-display",
                targetEnsureEngine = "target-engine",
                mainEnsureEngine = "main-engine",
                mainAppUid = {
                    throw RpcException(ErrorCode.UNAVAILABLE, "could not read the package uid")
                },
            )
            fail("expected the lookup failure")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        }
    }

    @Test
    fun withoutTheMainPackageServiceThereIsNoAppUidLookup() {
        var lookupCalled = false

        val scope = selectCompanionRemoveScope(
            targetUserId = 10,
            targetAppUid = 10101,
            companionAppUid = null,
            mainSettings = "main-settings",
            mainPackages = null,
            mainInstaller = "main-installer",
            mainDisplay = "main-display",
            targetEnsureEngine = "target-engine",
            mainEnsureEngine = "main-engine",
            mainAppUid = { _: String ->
                lookupCalled = true
                10303
            },
        )

        assertNull(scope.packages)
        assertNull(scope.appUid)
        assertFalse(lookupCalled)
    }
}
