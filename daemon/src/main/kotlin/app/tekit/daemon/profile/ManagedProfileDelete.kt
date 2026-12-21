package app.tekit.daemon.profile

import app.tekit.daemon.system.requireVpnProviderRemovable
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteFailure
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** How many delayed rechecks follow the first attempt to confirm deletion. */
internal const val PROFILE_DELETE_CONFIRM_CHECKS = 40

/** The delay between two profile deletion rechecks. */
internal const val PROFILE_DELETE_CONFIRM_INTERVAL_MS = 500L

/** The profile operations `managedProfile.delete` needs, expressed without Android types. */
internal interface ManagedProfileDeleteDevices {
    fun profiles(parentUserId: Int): List<ProfileUser>

    /** Checks the exact user ID, including a running deletion the profile list can omit. */
    fun userExists(userId: Int): Boolean

    /** Whether the system exposes a profile deletion method the uid 1000 daemon may call. */
    fun supportsDelete(): Boolean

    /** Asks the system to delete [userId]; returns the system's reported result. */
    fun deleteProfile(userId: Int): Boolean
}

/** Deletes the confirmed target, settles its marker on evidence of absence, and stops. */
internal class ManagedProfileDelete(
    private val targetUserId: Int,
    private val devices: ManagedProfileDeleteDevices,
    private val recoverCompanionSetup: () -> Unit,
    private val readMainVpnProvider: () -> String?,
    private val readMarker: () -> String?,
    private val writeMarker: (String?) -> Unit,
    private val stopMainEnsure: () -> Unit,
    private val scheduleShutdown: () -> Unit,
    private val recordError: (String) -> Unit,
    private val log: (String) -> Unit = {},
    private val waitForDeletion: () -> Unit = {},
    private val confirmChecks: Int = PROFILE_DELETE_CONFIRM_CHECKS,
) {
    fun run(): ManagedProfileDeleteResult {
        val profiles = try {
            devices.profiles(Endpoints.USER_ID)
        } catch (failure: Exception) {
            return failureResult("read the profiles of user ${Endpoints.USER_ID}", failure)
        }
        val pointer = try {
            readMarker()
        } catch (failure: Exception) {
            return failureResult("read ${Endpoints.MANAGED_PROFILE_USER_KEY}", failure)
        }
        val plan = ManagedProfileDeleteRules.decide(targetUserId, profiles)
        if ((pointer != null || plan.action == ManagedProfileDeleteAction.DELETE) &&
            !ManagedProfileDeleteRules.markerNames(pointer, targetUserId)
        ) {
            return failureResult(
                "delete managed profile",
                RpcException(ErrorCode.BAD_REQUEST, "The tekit profile pointer does not identify user $targetUserId"),
            )
        }
        return when (plan.action) {
            ManagedProfileDeleteAction.REFUSE -> ManagedProfileDeleteResult(
                listOf(
                    ManagedProfileDeleteFailure(
                        RpcError(
                            ErrorCode.BAD_REQUEST,
                            plan.reason ?: "user $targetUserId cannot be deleted as a managed profile",
                        ),
                    ),
                ),
            )
            ManagedProfileDeleteAction.CHECK_ABSENCE -> confirmDeletion(targetUserId)
            ManagedProfileDeleteAction.DELETE -> delete(plan)
        }
    }

    private fun finishConfirmedAbsent(profileUserId: Int): ManagedProfileDeleteResult {
        val failures = mutableListOf<ManagedProfileDeleteFailure>()
        stopMainEnsure()
        try {
            if (ManagedProfileDeleteRules.markerNames(readMarker(), profileUserId)) {
                writeMarker(null)
            }
        } catch (failure: Exception) {
            failures += ManagedProfileDeleteFailure(
                managedProfileDeleteError("clear ${Endpoints.MANAGED_PROFILE_USER_KEY}", failure),
            )
        }
        val cleanupFailures = failures.map {
            ManagedProfileDeleteFailure(
                it.error.copy(message = "managed profile $profileUserId is absent; ${it.error.message}"),
            )
        }
        cleanupFailures.forEach { recordError(it.error.message) }
        log("confirmed that managed profile $profileUserId is absent")
        scheduleShutdown()
        return ManagedProfileDeleteResult(cleanupFailures)
    }

    private fun delete(plan: ManagedProfileDeletePlan): ManagedProfileDeleteResult {
        val profileUserId = plan.profileUserId
            ?: return ManagedProfileDeleteResult(
                listOf(
                    ManagedProfileDeleteFailure(
                        RpcError(
                            ErrorCode.INTERNAL,
                            "the managed-profile deletion plan has no profile user",
                        ),
                    ),
                ),
            )
        val exists = try {
            devices.userExists(profileUserId)
        } catch (failure: Exception) {
            return failureResult("check whether user $profileUserId exists", failure)
        }
        if (!exists) return finishConfirmedAbsent(profileUserId)
        val supported = try {
            devices.supportsDelete()
        } catch (failure: Exception) {
            return failureResult("check the managed-profile deletion method", failure)
        }
        if (!supported) {
            return ManagedProfileDeleteResult(
                listOf(
                    ManagedProfileDeleteFailure(
                        RpcError(
                            ErrorCode.UNAVAILABLE,
                            "the system UserManager has no profile deletion method for user $profileUserId",
                        ),
                    ),
                ),
            )
        }
        try {
            recoverCompanionSetup()
        } catch (failure: Exception) {
            return failureResult("recover the previous Companion setup before deleting the managed profile", failure)
        }
        try {
            requireVpnProviderRemovable(readMainVpnProvider(), Endpoints.APP_PACKAGE)
        } catch (failure: Exception) {
            return failureResult("check the Main User VPN before deleting the managed profile", failure)
        }
        val deleteFailure = try {
            if (devices.deleteProfile(profileUserId)) {
                null
            } else {
                RpcException(ErrorCode.TIMEOUT, "Android did not accept the deletion request")
            }
        } catch (failure: Exception) {
            failure
        }
        return confirmDeletion(profileUserId, deleteFailure)
    }

    private fun confirmDeletion(
        profileUserId: Int,
        deleteFailure: Exception? = null,
    ): ManagedProfileDeleteResult {
        var readFailure: Exception? = null
        for (check in 0..confirmChecks) {
            val exists = try {
                readFailure = null
                devices.userExists(profileUserId)
            } catch (failure: Exception) {
                readFailure = failure
                null
            }
            if (exists == false) return finishConfirmedAbsent(profileUserId)
            if (check < confirmChecks) waitForDeletion()
        }
        val detail = if (readFailure == null) {
            "user $profileUserId is still present after the confirmation window"
        } else {
            "could not read user $profileUserId: ${readFailure.describe()}"
        }
        val code = if (readFailure == null && deleteFailure is RpcException) {
            deleteFailure.code
        } else {
            ErrorCode.TIMEOUT
        }
        val platformDetail = deleteFailure?.let { "; ${it.describe()}" }.orEmpty()
        val message = "managed profile deletion could not be confirmed: $detail$platformDetail"
        recordError(message)
        return ManagedProfileDeleteResult(listOf(ManagedProfileDeleteFailure(RpcError(code, message))))
    }

    private fun failureResult(what: String, failure: Exception): ManagedProfileDeleteResult =
        ManagedProfileDeleteResult(
            listOf(ManagedProfileDeleteFailure(managedProfileDeleteError(what, failure))),
        )

    private fun managedProfileDeleteError(what: String, failure: Exception): RpcError {
        if (failure is RpcException) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code.name
            return RpcError(failure.code, "$what: $detail")
        }
        return RpcError(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}")
    }
}
