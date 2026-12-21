package app.tekit.adb

import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

internal data class ProfileUser(
    val userId: Int,
    val enabledWorkProfileOfMain: Boolean,
    val initialized: Boolean,
    val quietModeEnabled: Boolean,
)

internal interface ProfilePlatform {
    fun readPointer(): String?
    fun writePointer(userId: Int)
    fun createProfile(): Int?

    /** Returns null when Android reports the exact user absent. An unavailable lookup throws. */
    fun userInfo(userId: Int): ProfileUser?
    fun profileOwner(userId: Int): String?
    fun isTekitAdminActive(userId: Int): Boolean
    fun registerProfileOwner(userId: Int)
    fun isRunningAndUnlocked(userId: Int): Boolean
    fun startAndAwaitReady(userId: Int): Boolean
}

internal data class InstalledPrimary(val userId: Int, val sourceDir: String)

/** Prepares Primary in the work profile named by the device's deployment pointer. */
internal class ProvisionedProfile(private val platform: ProfilePlatform) {
    fun installPrimary(
        expectedSha256: String,
        requireWakeLock: () -> Unit,
        preflightNewProfile: () -> Unit,
        readInstalledPrimary: (userId: Int) -> InstalledPrimaryApk,
        installApk: (userId: Int, freshProfile: Boolean) -> Unit,
    ): InstalledPrimary {
        fun readVerifiedPrimary(userId: Int): InstalledPrimary {
            val apk = readInstalledPrimary(userId)
            apk.requireMatchingStagedApk(userId, expectedSha256)
            return InstalledPrimary(userId, apk.sourceDir)
        }

        val pointer = readPointer()
        val pointedUserId = pointer?.let(::parsePointer)
        val pointedProfile = pointedUserId?.let(::readUser)
        if (pointedUserId != null && pointedProfile != null) {
            val profile = requireOwnedWorkProfile(pointedUserId, pointedProfile)
            val userId = profile.userId
            if (profile.initialized) {
                requireProfileReady(profile)
                requireWakeLock()
                installApk(userId, false)
                return readVerifiedPrimary(userId)
            }

            val primary = readVerifiedPrimary(userId)
            if (requireOwnedWorkProfile(userId).initialized) {
                throw BootstrapFailure("Work profile user $userId was initialized while verifying its installed APK")
            }
            requireWakeLock()
            requireSelectedPointer(userId)
            startAndRequireReady(userId)
            return primary
        }

        requireWakeLock()
        preflightNewProfile()
        requireProvisioningPointer(pointer, pointedUserId)
        requireWakeLock()
        val userId = platformStep("create an Android work profile", platform::createProfile)
            ?: throw BootstrapFailure("Android refused to create the work profile")
        if (userId !in 1..Endpoints.MAX_USER_ID) {
            throw BootstrapFailure("Android returned an invalid work profile user ID ($userId)")
        }
        requireWorkProfile(userId)
        try {
            requireWakeLock()
            requireProvisioningPointer(pointer, pointedUserId?.takeUnless { it == userId })
        } catch (failure: BootstrapFailure) {
            throw BootstrapFailure(
                "Created work profile user $userId but did not record the pointer: ${failure.message}",
                failure,
            )
        }
        platformStep("record work profile user $userId") { platform.writePointer(userId) }
        if (readPointer() != userId.toString()) {
            throw BootstrapFailure("Could not record work profile user $userId")
        }
        requireWakeLock()
        installApk(userId, true)
        val primary = readVerifiedPrimary(userId)
        if (readOwner(userId) != null) {
            throw BootstrapFailure("Work profile user $userId already has a Profile Owner")
        }
        requireWakeLock()
        platformStep("register the tekit Profile Owner in work profile user $userId") {
            platform.registerProfileOwner(userId)
        }
        requireTekitOwner(userId)
        requireWakeLock()
        startAndRequireReady(userId)
        return primary
    }

    private fun startAndRequireReady(userId: Int) {
        if (!platformStep("start and wait for work profile user $userId") { platform.startAndAwaitReady(userId) }) {
            throw BootstrapFailure("Android did not start and unlock work profile user $userId")
        }
        requireSelectedProfileReady(userId)
    }

    fun requireSelectedProfileReady(userId: Int) {
        requireSelectedPointer(userId)
        requireProfileReady(requireOwnedWorkProfile(userId))
    }

    private fun requireSelectedPointer(userId: Int) {
        if (readPointer() != userId.toString()) {
            throw BootstrapFailure(
                "The ${Endpoints.MANAGED_PROFILE_USER_KEY} deployment pointer does not match work profile user $userId",
            )
        }
    }

    fun requireExistingProfile(): Int {
        val pointer = readPointer()
            ?: throw BootstrapFailure("Missing ${Endpoints.MANAGED_PROFILE_USER_KEY} deployment pointer")
        val userId = parsePointer(pointer)
        requireProfileReady(requireOwnedWorkProfile(userId))
        return userId
    }

    private fun parsePointer(pointer: String): Int =
        Endpoints.parseManagedProfileUserId(pointer)
            ?: throw BootstrapFailure("Invalid ${Endpoints.MANAGED_PROFILE_USER_KEY} deployment pointer")

    private fun requireProfileReady(profile: ProfileUser) {
        val userId = profile.userId
        if (!profile.initialized || !platformStep("read work profile user $userId availability") {
                platform.isRunningAndUnlocked(userId)
            }
        ) {
            throw BootstrapFailure("Work profile user $userId must be initialized, running and unlocked")
        }
    }

    private fun readPointer(): String? =
        platformStep("read ${Endpoints.MANAGED_PROFILE_USER_KEY}", platform::readPointer)

    private fun requireProvisioningPointer(previous: String?, absentUserId: Int?) {
        if (absentUserId != null && readUser(absentUserId) != null) {
            throw BootstrapFailure("Android user $absentUserId is present during work profile provisioning")
        }
        // The deletion executor can clear the absent user's pointer during provisioning.
        val current = readPointer()
        if (current != null && current != previous) {
            throw BootstrapFailure("The ${Endpoints.MANAGED_PROFILE_USER_KEY} deployment pointer changed")
        }
    }

    private fun readUser(userId: Int): ProfileUser? =
        platformStep("read Android user $userId") { platform.userInfo(userId) }

    private fun requireWorkProfile(userId: Int, profile: ProfileUser? = readUser(userId)): ProfileUser {
        if (profile == null || profile.userId != userId || !profile.enabledWorkProfileOfMain) {
            throw BootstrapFailure("User $userId is not an enabled work profile of Main User")
        }
        return profile
    }

    private fun requireOwnedWorkProfile(userId: Int, user: ProfileUser? = readUser(userId)): ProfileUser {
        val profile = requireWorkProfile(userId, user)
        requireTekitOwner(userId)
        if (profile.quietModeEnabled) {
            throw BootstrapFailure("Quiet mode must be off for work profile user $userId")
        }
        return profile
    }

    private fun readOwner(userId: Int): String? =
        platformStep("read the Profile Owner for user $userId") { platform.profileOwner(userId) }

    private fun requireTekitOwner(userId: Int) {
        if (readOwner(userId) != EXPECTED_PROFILE_OWNER) {
            throw BootstrapFailure("Work profile user $userId does not have the expected tekit Profile Owner")
        }
        if (!platformStep("verify the tekit administrator for user $userId") { platform.isTekitAdminActive(userId) }) {
            throw BootstrapFailure("The tekit administrator is inactive for user $userId")
        }
    }
}

internal const val EXPECTED_PROFILE_OWNER =
    "${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.primary.PrimaryAdminReceiver"

private inline fun <T> platformStep(step: String, block: () -> T): T = try {
    block()
} catch (failure: InvocationTargetException) {
    val cause = failure.targetException
    throw BootstrapFailure("Could not $step (${cause.describe()})", cause)
} catch (failure: BootstrapFailure) {
    throw failure
} catch (failure: Exception) {
    throw BootstrapFailure("Could not $step (${failure.describe()})", failure)
} catch (failure: LinkageError) {
    throw BootstrapFailure("Could not $step (${failure.describe()})", failure)
}
