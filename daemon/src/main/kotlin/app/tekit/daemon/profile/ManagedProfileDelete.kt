package app.tekit.daemon.profile

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteFailure
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** The profile operations `managedProfile.delete` needs, expressed without Android types. */
internal interface ManagedProfileDeleteDevices {
    fun profiles(parentUserId: Int): List<ProfileUser>

    /** Whether the system exposes a profile deletion method the uid 1000 daemon may call. */
    fun supportsDelete(): Boolean

    /** Asks the system to delete [userId]; returns the system's reported result. */
    fun deleteProfile(userId: Int): Boolean
}

/**
 * The one-shot deletion of the managed profile selected by [ManagedProfileDeleteRules],
 * independent of Android bindings and clocks.
 *
 * A daemon targeting a managed profile deletes that target after the reply and exits, because the
 * system removes the managed Primary App together with the profile. A daemon targeting the main
 * user resolves the profile from the marker, deletes it when it names a managed profile, and stays
 * serving. An already absent profile or a stale marker is idempotent.
 *
 * The deletion itself runs through [scheduleAfterReply], so the reply frame leaves the daemon
 * before the managed App is removed; the App receives the preflight result. After the scheduled
 * deletion, the profile list decides the observable outcome. A profile that is still present is
 * recorded through [recordError] and leaves the daemon serving. When the profile is absent, the
 * marker is cleared when it names the deleted profile and the daemon exits only when it targets
 * that profile. A marker cleanup failure is recorded through [recordError]; the target daemon still
 * exits because its profile is gone.
 */
internal class ManagedProfileDelete(
    private val targetUserId: Int,
    private val devices: ManagedProfileDeleteDevices,
    private val readMarker: () -> String?,
    private val writeMarker: (String?) -> Unit,
    private val scheduleAfterReply: (() -> Unit) -> Unit,
    private val shutdown: () -> Unit,
    private val recordError: (String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    fun run(): ManagedProfileDeleteResult {
        val profiles = try {
            devices.profiles(Endpoints.USER_ID)
        } catch (failure: Exception) {
            return failureResult("read the profiles of user ${Endpoints.USER_ID}", failure)
        }
        val marker = try {
            readMarker()
        } catch (failure: Exception) {
            return failureResult("read ${Endpoints.MANAGED_PROFILE_USER_KEY}", failure)
        }
        val plan = ManagedProfileDeleteRules.decide(targetUserId, profiles, marker)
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
            ManagedProfileDeleteAction.ALREADY_ABSENT -> finishAlreadyAbsent(plan)
            ManagedProfileDeleteAction.DELETE -> scheduleDelete(plan)
        }
    }

    private fun finishAlreadyAbsent(plan: ManagedProfileDeletePlan): ManagedProfileDeleteResult {
        val failures = mutableListOf<ManagedProfileDeleteFailure>()
        if (plan.clearMarker) {
            try {
                writeMarker(null)
            } catch (failure: Exception) {
                failures += ManagedProfileDeleteFailure(
                    managedProfileDeleteError("clear ${Endpoints.MANAGED_PROFILE_USER_KEY}", failure),
                )
            }
        }
        if (plan.exitAfter) {
            scheduleAfterReply { shutdown() }
        }
        log("no managed profile to delete for daemon target $targetUserId")
        return ManagedProfileDeleteResult(failures)
    }

    private fun scheduleDelete(plan: ManagedProfileDeletePlan): ManagedProfileDeleteResult {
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
        scheduleAfterReply { deleteNow(profileUserId, plan.exitAfter) }
        log("scheduled the deletion of managed profile $profileUserId after the reply")
        return ManagedProfileDeleteResult(emptyList())
    }

    private fun deleteNow(profileUserId: Int, exitAfter: Boolean) {
        var reportedFailure: String? = null
        val reportedRemoved = try {
            devices.deleteProfile(profileUserId)
        } catch (failure: Exception) {
            reportedFailure = "delete managed profile $profileUserId: ${failure.describe()}"
            false
        }
        val stillPresent = try {
            devices.profiles(Endpoints.USER_ID).any { it.userId == profileUserId }
        } catch (failure: Exception) {
            // The list is unreadable; trust a successful delete and keep a failed one unconfirmed.
            !reportedRemoved
        }
        if (stillPresent) {
            val message = reportedFailure ?: "managed profile $profileUserId is still present after deletion"
            recordError(message)
            log(message)
            return
        }
        if (reportedFailure != null) {
            log("managed profile $profileUserId is absent; deletion reported: $reportedFailure")
        }
        clearMarkerAfterDeletion(profileUserId)
        log("deleted managed profile $profileUserId")
        if (exitAfter) {
            shutdown()
        }
    }

    private fun clearMarkerAfterDeletion(profileUserId: Int) {
        try {
            if (ManagedProfileDeleteRules.markerNames(readMarker(), profileUserId)) {
                writeMarker(null)
                log("cleared ${Endpoints.MANAGED_PROFILE_USER_KEY} for user $profileUserId")
            }
        } catch (failure: Exception) {
            val message = "managed profile $profileUserId is gone but " +
                "${Endpoints.MANAGED_PROFILE_USER_KEY} was not cleared: ${failure.describe()}"
            recordError(message)
            log(message)
        }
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
