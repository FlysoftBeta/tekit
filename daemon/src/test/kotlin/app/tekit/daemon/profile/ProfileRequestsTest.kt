package app.tekit.daemon.profile

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ProfileActivateParams
import app.tekit.protocol.ProfileEnsureParams
import app.tekit.protocol.ProfileInstallSelfParams
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ProfileRequestsTest {
    @Test
    fun ensureAcceptsAPositiveNameAndBoundedTimeout() {
        ProfileRequests.requireValidEnsure(ProfileEnsureParams("Work", 1))
        ProfileRequests.requireValidEnsure(
            ProfileEnsureParams("Work", ProfileRequests.MAX_ENSURE_TIMEOUT_MS),
        )
    }

    @Test
    fun ensureRejectsBlankNamesAndBadTimeouts() {
        assertBadRequest {
            ProfileRequests.requireValidEnsure(ProfileEnsureParams("", 1))
        }
        assertBadRequest {
            ProfileRequests.requireValidEnsure(ProfileEnsureParams("   ", 1))
        }
        assertBadRequest {
            ProfileRequests.requireValidEnsure(ProfileEnsureParams("Work", 0))
        }
        assertBadRequest {
            ProfileRequests.requireValidEnsure(ProfileEnsureParams("Work", -1))
        }
        assertBadRequest {
            ProfileRequests.requireValidEnsure(
                ProfileEnsureParams("Work", ProfileRequests.MAX_ENSURE_TIMEOUT_MS + 1),
            )
        }
    }

    @Test
    fun activateAcceptsAProfileUser() {
        ProfileRequests.requireValidActivate(ProfileActivateParams(10))
        ProfileRequests.requireValidActivate(ProfileActivateParams(Endpoints.MAX_USER_ID))
    }

    @Test
    fun activateRejectsInvalidProfileUsers() {
        assertBadRequest {
            ProfileRequests.requireValidActivate(ProfileActivateParams(0))
        }
        assertBadRequest {
            ProfileRequests.requireValidActivate(ProfileActivateParams(-1))
        }
        assertBadRequest {
            ProfileRequests.requireValidActivate(ProfileActivateParams(Endpoints.MAX_USER_ID + 1))
        }
    }

    @Test
    fun installSelfAcceptsAProfileUserAndBoundedTimeout() {
        ProfileRequests.requireValidInstallSelf(ProfileInstallSelfParams(10, 1))
        ProfileRequests.requireValidInstallSelf(
            ProfileInstallSelfParams(10, ProfileRequests.MAX_INSTALL_TIMEOUT_MS),
        )
    }

    @Test
    fun installSelfRejectsBadUsersAndTimeouts() {
        assertBadRequest {
            ProfileRequests.requireValidInstallSelf(ProfileInstallSelfParams(0, 1))
        }
        assertBadRequest {
            ProfileRequests.requireValidInstallSelf(ProfileInstallSelfParams(-1, 1))
        }
        assertBadRequest {
            ProfileRequests.requireValidInstallSelf(
                ProfileInstallSelfParams(Endpoints.MAX_USER_ID + 1, 1),
            )
        }
        assertBadRequest {
            ProfileRequests.requireValidInstallSelf(ProfileInstallSelfParams(10, 0))
        }
        assertBadRequest {
            ProfileRequests.requireValidInstallSelf(
                ProfileInstallSelfParams(10, ProfileRequests.MAX_INSTALL_TIMEOUT_MS + 1),
            )
        }
    }

    @Test
    fun selfInstallPlanInstallsMissingAndOlderOnly() {
        assertEquals(SelfInstallPlan.INSTALL, selfInstallPlan(null, 109))
        assertEquals(SelfInstallPlan.INSTALL, selfInstallPlan(108, 109))
        assertEquals(SelfInstallPlan.ALREADY_INSTALLED, selfInstallPlan(109, 109))
        assertEquals(SelfInstallPlan.REFUSE_NEWER, selfInstallPlan(110, 109))
    }

    private fun assertBadRequest(block: () -> Unit) {
        try {
            block()
            fail("the request should have been rejected")
        } catch (failure: RpcException) {
            assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        }
    }
}
