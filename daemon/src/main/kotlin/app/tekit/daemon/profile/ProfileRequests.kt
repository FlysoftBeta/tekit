package app.tekit.daemon.profile

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ProfileActivateParams
import app.tekit.protocol.ProfileEnsureParams
import app.tekit.protocol.ProfileInstallSelfParams
import app.tekit.protocol.RpcException

/**
 * The request bounds of the profile methods. A profile creation may have to start a whole user,
 * and a self install writes and verifies the App APK, so both timeouts are capped as well as
 * required to be positive. Activation names only the target profile user.
 */
internal object ProfileRequests {
    const val MAX_ENSURE_TIMEOUT_MS = 120_000L
    const val MAX_INSTALL_TIMEOUT_MS = 600_000L

    fun requireValidEnsure(params: ProfileEnsureParams) {
        if (params.name.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the profile name is blank")
        }
        if (params.timeoutMs <= 0) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "profile timeout ${params.timeoutMs} is not positive",
            )
        }
        if (params.timeoutMs > MAX_ENSURE_TIMEOUT_MS) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "profile timeout ${params.timeoutMs} exceeds $MAX_ENSURE_TIMEOUT_MS",
            )
        }
    }

    fun requireValidActivate(params: ProfileActivateParams) {
        if (params.profileUserId <= 0 || params.profileUserId > Endpoints.MAX_USER_ID) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "profile user id ${params.profileUserId} is not a valid user id",
            )
        }
    }

    fun requireValidInstallSelf(params: ProfileInstallSelfParams) {
        if (params.profileUserId <= 0 || params.profileUserId > Endpoints.MAX_USER_ID) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "profile user id ${params.profileUserId} is not a valid user id",
            )
        }
        if (params.timeoutMs <= 0) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "install timeout ${params.timeoutMs} is not positive",
            )
        }
        if (params.timeoutMs > MAX_INSTALL_TIMEOUT_MS) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "install timeout ${params.timeoutMs} exceeds $MAX_INSTALL_TIMEOUT_MS",
            )
        }
    }
}

/** What one self-install call does after reading the profile's installed version. */
internal enum class SelfInstallPlan {
    INSTALL,
    ALREADY_INSTALLED,
    REFUSE_NEWER,
}

/**
 * The self-install decision of one profile. A same-version install is idempotent, a newer installed
 * version is refused instead of downgraded, and only an absent or older package is installed.
 */
internal fun selfInstallPlan(installedVersionCode: Int?, targetVersionCode: Int): SelfInstallPlan = when {
    installedVersionCode == null -> SelfInstallPlan.INSTALL
    installedVersionCode > targetVersionCode -> SelfInstallPlan.REFUSE_NEWER
    installedVersionCode == targetVersionCode -> SelfInstallPlan.ALREADY_INSTALLED
    else -> SelfInstallPlan.INSTALL
}
