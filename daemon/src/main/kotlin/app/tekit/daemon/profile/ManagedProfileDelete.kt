package app.tekit.daemon.profile

import app.tekit.daemon.ensure.clearAutoActivationMirror
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteFailure
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** How many delayed rechecks confirm a deletion before it is recorded as failed. */
internal const val PROFILE_DELETE_CONFIRM_CHECKS = 10

/** The delay between two profile deletion rechecks. */
internal const val PROFILE_DELETE_CONFIRM_INTERVAL_MS = 200L

/** The profile operations `managedProfile.delete` needs, expressed without Android types. */
internal interface ManagedProfileDeleteDevices {
    fun profiles(parentUserId: Int): List<ProfileUser>

    /** Whether the system exposes a profile deletion method the uid 1000 daemon may call. */
    fun supportsDelete(): Boolean

    /** Asks the system to delete [userId]; returns the system's reported result. */
    fun deleteProfile(userId: Int): Boolean
}

/**
 * The one-shot deletion of the daemon's managed profile, independent of Android bindings and
 * clocks.
 *
 * The daemon target is always a managed profile. The target profile is deleted after the reply and
 * the daemon exits once the profile is confirmed gone, because the system removes the managed
 * Primary App together with the profile. An already absent target or a marker naming another
 * profile is idempotent.
 *
 * The deletion itself runs through [scheduleAfterReply], so the reply frame leaves the daemon
 * before the managed App is removed; the App receives the preflight result. A system deletion can
 * return before the profile leaves the profile list, so the daemon rechecks the list up to
 * [confirmChecks] times with [waitForDeletion] between checks. Only a profile still present after
 * that bounded window is recorded through [recordError]; a profile that disappears within the
 * window clears its marker, clears the main-user auto-activation mirror and exits the daemon. An
 * already absent target clears the same main-user values before the reply. The main-user ensure
 * engine is stopped before those values are cleared, so it cannot write the mirror again from the
 * last policy; it keeps running when the target profile is still present. When the list cannot be
 * read, a successful delete is trusted and a failed one stays unconfirmed. After the reply, a marker
 * or mirror cleanup failure is recorded through [recordError]; the target daemon still exits
 * because its profile is gone. For an already absent target a cleanup failure is returned in the
 * result.
 */
internal class ManagedProfileDelete(
    private val targetUserId: Int,
    private val devices: ManagedProfileDeleteDevices,
    private val readMarker: () -> String?,
    private val writeMarker: (String?) -> Unit,
    private val readAutoActivation: () -> String?,
    private val writeAutoActivation: (String?) -> Unit,
    private val stopMainEnsure: () -> Unit,
    private val scheduleAfterReply: (() -> Unit) -> Unit,
    private val shutdown: () -> Unit,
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
        stopMainEnsure()
        if (plan.clearMarker) {
            try {
                writeMarker(null)
            } catch (failure: Exception) {
                failures += ManagedProfileDeleteFailure(
                    managedProfileDeleteError("clear ${Endpoints.MANAGED_PROFILE_USER_KEY}", failure),
                )
            }
        }
        try {
            clearAutoActivationMirror(readAutoActivation, writeAutoActivation)
        } catch (failure: Exception) {
            failures += ManagedProfileDeleteFailure(
                managedProfileDeleteError("clear ${Endpoints.AUTO_ACTIVATION_ENABLED_KEY}", failure),
            )
        }
        scheduleAfterReply { shutdown() }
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
        scheduleAfterReply { deleteNow(profileUserId) }
        log("scheduled the deletion of managed profile $profileUserId after the reply")
        return ManagedProfileDeleteResult(emptyList())
    }

    private fun deleteNow(profileUserId: Int) {
        var reportedFailure: String? = null
        val reportedRemoved = try {
            devices.deleteProfile(profileUserId)
        } catch (failure: Exception) {
            reportedFailure = "delete managed profile $profileUserId: ${failure.describe()}"
            false
        }
        if (stillPresentAfterWindow(profileUserId, reportedRemoved)) {
            val message = reportedFailure ?: "managed profile $profileUserId is still present after deletion"
            recordError(message)
            log(message)
            return
        }
        if (reportedFailure != null) {
            log("managed profile $profileUserId is absent; deletion reported: $reportedFailure")
        }
        stopMainEnsure()
        clearMarkerAfterDeletion(profileUserId)
        clearAutoActivationAfterDeletion()
        log("deleted managed profile $profileUserId")
        shutdown()
    }

    /**
     * Rechecks the profile list with a bounded number of delayed retries. The list can still name
     * the profile right after `removeUserEvenWhenDisallowed` returns; only a profile still present
     * after the whole window confirms failure. An unreadable list trusts a successful delete and
     * keeps a failed one unconfirmed.
     */
    private fun stillPresentAfterWindow(profileUserId: Int, reportedRemoved: Boolean): Boolean {
        var checks = 0
        while (true) {
            val present = try {
                devices.profiles(Endpoints.USER_ID).any { it.userId == profileUserId }
            } catch (failure: Exception) {
                return !reportedRemoved
            }
            if (!present) {
                return false
            }
            if (checks >= confirmChecks) {
                return true
            }
            checks += 1
            waitForDeletion()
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

    private fun clearAutoActivationAfterDeletion() {
        try {
            if (clearAutoActivationMirror(readAutoActivation, writeAutoActivation)) {
                log("cleared ${Endpoints.AUTO_ACTIVATION_ENABLED_KEY}")
            }
        } catch (failure: Exception) {
            val message = "managed profile is gone but " +
                "${Endpoints.AUTO_ACTIVATION_ENABLED_KEY} was not cleared: ${failure.describe()}"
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
