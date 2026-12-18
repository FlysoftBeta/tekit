package app.tekit.daemon.profile

import app.tekit.protocol.Endpoints

/** The timeout the helper waits for the selected profile to become running and unlocked. */
internal const val PROFILE_SETUP_READY_TIMEOUT_MS = 60_000L

private const val PROFILE_SETUP_POLL_INTERVAL_MS = 500L

/** An expected helper failure; the message is written to the result file. */
internal class ProfileSetupFailure(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** The Android profile operations the setup flow needs, expressed without Android types. */
internal interface ProfileSetupDevices {
    fun profiles(parentUserId: Int): List<ProfileUser>

    fun createProfile(name: String, parentUserId: Int, disallowedPackages: Array<String>): Int?

    fun startUserInBackground(userId: Int): Boolean

    fun isUserRunning(userId: Int): Boolean

    fun isUserUnlocked(userId: Int): Boolean
}

/**
 * The one-shot setup of the main user's managed profile, independent of Android bindings and
 * clocks.
 *
 * The marker read and write, the disallowed package list, the profile operations, the time source
 * and the sleep are supplied by the caller. The flow creates a profile only when the marker is
 * absent and the main user has no managed profile, writes the marker immediately after the
 * creation, and waits for the selected profile to become running, unlocked and initialized. An
 * existing profile is adopted only when its marker matches it and it is enabled and not quiet. A
 * failure leaves the marker and the profile in place; the caller reports the reason and exits
 * non-zero.
 */
internal class ProfileSetup(
    private val devices: ProfileSetupDevices,
    private val readMarker: () -> String?,
    private val writeMarker: (String) -> Unit,
    private val disallowedPackages: () -> List<String>,
    private val now: () -> Long,
    private val sleep: (Long) -> Unit,
    private val timeoutMs: Long = PROFILE_SETUP_READY_TIMEOUT_MS,
) {
    fun run(): Int {
        val decision = ProfileSetupRules.decide(
            parentUserId = Endpoints.USER_ID,
            users = devices.profiles(Endpoints.USER_ID),
            marker = readMarker(),
        )
        return when (decision.action) {
            ProfileSetupAction.CREATE -> createProfile()
            ProfileSetupAction.ADOPT -> {
                val userId = decision.userId
                    ?: throw ProfileSetupFailure("the adopted profile has no user id")
                awaitReady(userId)
                userId
            }
            ProfileSetupAction.CONFLICT -> throw ProfileSetupFailure(
                "managed profile setup conflict: ${decision.conflict}",
            )
        }
    }

    private fun createProfile(): Int {
        val created = devices.createProfile(
            ProfileSetupRules.PROFILE_NAME,
            Endpoints.USER_ID,
            disallowedPackages().toTypedArray(),
        ) ?: throw ProfileSetupFailure(
            "the system did not create managed profile '${ProfileSetupRules.PROFILE_NAME}' " +
                "(createProfileForUserEvenWhenDisallowed returned null)",
        )
        if (!ProfileSetupRules.isValidUserId(created)) {
            throw ProfileSetupFailure(
                "the system created managed profile with invalid user id $created",
            )
        }
        writeMarker(created.toString())
        awaitReady(created)
        return created
    }

    /**
     * Starts the profile only when it is not running, then polls until it is running, unlocked and
     * initialized. An unreadable initialized flag does not block a running, unlocked profile. The
     * profile is left in place on timeout; the marker was written before this call.
     */
    private fun awaitReady(userId: Int) {
        if (!devices.isUserRunning(userId)) {
            val started = devices.startUserInBackground(userId)
            if (!started && !devices.isUserRunning(userId)) {
                throw ProfileSetupFailure(
                    "the system did not start managed profile $userId in the background",
                )
            }
        }
        val deadline = now() + timeoutMs
        while (true) {
            val running = devices.isUserRunning(userId)
            val unlocked = devices.isUserUnlocked(userId)
            val initialized = initializedOf(userId)
            if (running && unlocked && initialized != false) {
                return
            }
            if (now() >= deadline) {
                throw ProfileSetupFailure(
                    "managed profile $userId did not become ready within ${timeoutMs}ms " +
                        "(running=$running, unlocked=$unlocked, initialized=$initialized)",
                )
            }
            sleep(PROFILE_SETUP_POLL_INTERVAL_MS)
        }
    }

    /** Null when the profile list cannot be read, so a query failure does not block a ready profile. */
    private fun initializedOf(userId: Int): Boolean? = try {
        val profile = devices.profiles(Endpoints.USER_ID).firstOrNull { it.userId == userId }
        profile?.initialized ?: false
    } catch (_: RuntimeException) {
        null
    }
}
