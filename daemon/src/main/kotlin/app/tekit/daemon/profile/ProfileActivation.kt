package app.tekit.daemon.profile

/**
 * The pure checks of `profile.activate`, independent of Android types.
 *
 * Activation requires the requested user to be an enabled, non-quiet managed child of the parent
 * with a known absent profile owner, and the installed `app.tekit` in that user to be the same
 * version and certificate as the attached session with no split APKs. A profile that is disabled
 * or quiet is refused; it is never enabled or un-quieted here. Readiness requires the user to be
 * running, unlocked and not initialized=false; an initialized flag that the system could not read
 * is not treated as false.
 */
internal enum class ActivationRefusal {
    NOT_MANAGED_PROFILE,
    DISABLED,
    QUIET,
    OWNER_UNKNOWN,
    OWNER_PRESENT,
    APP_NOT_INSTALLED,
    APP_VERSION_MISMATCH,
    APP_SIGNATURE_UNREADABLE,
    APP_SIGNATURE_MISMATCH,
    APP_SPLITS,
    USER_NOT_RUNNING,
    USER_NOT_UNLOCKED,
    USER_NOT_INITIALIZED,
}

/** The facts of the target profile's `app.tekit` that activation compares with the session. */
internal data class ActivationApp(
    val versionCode: Int,
    val signerMd5: String?,
    val splits: Boolean,
)

internal object ProfileActivation {
    fun profileRefusal(profile: ProfileUser?, parentUserId: Int): ActivationRefusal? = when {
        profile == null || profile.userId == parentUserId || !profile.managed ->
            ActivationRefusal.NOT_MANAGED_PROFILE
        !profile.enabled -> ActivationRefusal.DISABLED
        profile.quietMode -> ActivationRefusal.QUIET
        else -> null
    }

    fun ownerRefusal(owner: ProfileOwner): ActivationRefusal? = when {
        !owner.ownerKnown -> ActivationRefusal.OWNER_UNKNOWN
        owner.owner != null -> ActivationRefusal.OWNER_PRESENT
        else -> null
    }

    fun appRefusal(
        installed: ActivationApp?,
        sessionVersionCode: Int,
        sessionSignature: String,
    ): ActivationRefusal? = when {
        installed == null -> ActivationRefusal.APP_NOT_INSTALLED
        installed.versionCode != sessionVersionCode -> ActivationRefusal.APP_VERSION_MISMATCH
        installed.signerMd5 == null -> ActivationRefusal.APP_SIGNATURE_UNREADABLE
        installed.signerMd5 != sessionSignature -> ActivationRefusal.APP_SIGNATURE_MISMATCH
        installed.splits -> ActivationRefusal.APP_SPLITS
        else -> null
    }

    fun readinessRefusal(
        running: Boolean,
        unlocked: Boolean,
        initialized: Boolean?,
    ): ActivationRefusal? = when {
        !running -> ActivationRefusal.USER_NOT_RUNNING
        !unlocked -> ActivationRefusal.USER_NOT_UNLOCKED
        initialized == false -> ActivationRefusal.USER_NOT_INITIALIZED
        else -> null
    }
}
