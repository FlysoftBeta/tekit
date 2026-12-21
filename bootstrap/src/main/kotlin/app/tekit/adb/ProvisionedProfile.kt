package app.tekit.adb

import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

internal data class ProfileUser(
    val userId: Int,
    val enabledWorkProfileOfMain: Boolean,
    val initialized: Boolean,
)

internal interface ProfilePlatform {
    fun readPointer(): String?
    fun writePointer(userId: Int)
    fun isProvisioningAllowed(): Boolean
    fun createProfile(): Int?
    fun userInfo(userId: Int): ProfileUser?
    fun profileOwner(userId: Int): String?
    fun isTekitAdminActive(userId: Int): Boolean
    fun registerProfileOwner(userId: Int)
    fun isRunningAndUnlocked(userId: Int): Boolean
    fun startAndAwaitReady(userId: Int): Boolean
}

internal data class InstalledPrimary(val userId: Int, val sourceDir: String)

/** Installs Primary for the work profile named by the device's deployment pointer. */
internal class ProvisionedProfile(private val platform: ProfilePlatform) {
    fun installPrimary(
        expectedSha256: String,
        requireWakeLock: () -> Unit,
        preflightNewProfile: () -> Unit,
        installAndRead: (userId: Int, freshProfile: Boolean) -> InstalledPrimaryApk,
    ): InstalledPrimary {
        fun install(userId: Int, freshProfile: Boolean): InstalledPrimary {
            val apk = installAndRead(userId, freshProfile)
            apk.requireMatchingStagedApk(userId, expectedSha256)
            return InstalledPrimary(userId, apk.sourceDir)
        }

        val pointer = readPointer()
        if (pointer != null) {
            val userId = requireExistingProfile(pointer)
            requireWakeLock()
            return install(userId, false)
        }

        if (!platformStep("check Android work profile provisioning policy", platform::isProvisioningAllowed)) {
            throw BootstrapFailure("Android does not allow work profile provisioning")
        }
        requireWakeLock()
        preflightNewProfile()
        requireWakeLock()
        val userId = platformStep("create an Android work profile", platform::createProfile)
            ?: throw BootstrapFailure("Android refused to create the work profile")
        if (userId !in 1..Endpoints.MAX_USER_ID) {
            throw BootstrapFailure("Android returned an invalid work profile user ID ($userId)")
        }
        requireWorkProfile(userId)
        try {
            requireWakeLock()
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
        val primary = install(userId, true)
        if (readOwner(userId) != null) {
            throw BootstrapFailure("Work profile user $userId already has a Profile Owner")
        }
        requireWakeLock()
        platformStep("register the tekit Profile Owner in work profile user $userId") {
            platform.registerProfileOwner(userId)
        }
        requireTekitOwner(userId)
        requireWakeLock()
        if (!platformStep("start and wait for work profile user $userId") { platform.startAndAwaitReady(userId) }) {
            throw BootstrapFailure("Android did not start and unlock work profile user $userId")
        }
        return primary
    }

    fun requireSelectedProfileReady(userId: Int) {
        if (readPointer() != userId.toString()) {
            throw BootstrapFailure(
                "The ${Endpoints.MANAGED_PROFILE_USER_KEY} deployment pointer does not match work profile user $userId",
            )
        }
        requireProfileReady(userId)
    }

    fun requireExistingProfile(): Int {
        val pointer = readPointer()
            ?: throw BootstrapFailure("Missing ${Endpoints.MANAGED_PROFILE_USER_KEY} deployment pointer")
        return requireExistingProfile(pointer)
    }

    private fun requireExistingProfile(pointer: String): Int {
        val userId = Endpoints.parseManagedProfileUserId(pointer)
            ?: throw BootstrapFailure("Invalid ${Endpoints.MANAGED_PROFILE_USER_KEY} deployment pointer")
        requireProfileReady(userId)
        return userId
    }

    private fun requireProfileReady(userId: Int) {
        val profile = requireWorkProfile(userId)
        requireTekitOwner(userId)
        if (!profile.initialized || !platformStep("read work profile user $userId availability") {
                platform.isRunningAndUnlocked(userId)
            }
        ) {
            throw BootstrapFailure("Work profile user $userId must be initialized, running and unlocked")
        }
    }

    private fun readPointer(): String? =
        platformStep("read ${Endpoints.MANAGED_PROFILE_USER_KEY}", platform::readPointer)

    private fun requireWorkProfile(userId: Int): ProfileUser {
        val profile = platformStep("read Android user $userId") { platform.userInfo(userId) }
        if (profile == null || profile.userId != userId || !profile.enabledWorkProfileOfMain) {
            throw BootstrapFailure("User $userId is not an enabled work profile of Main User")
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
