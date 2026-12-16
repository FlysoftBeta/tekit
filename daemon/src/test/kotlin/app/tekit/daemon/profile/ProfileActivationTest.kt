package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileActivationTest {
    private val app = ActivationApp(versionCode = 109, signerMd5 = "abc123", splits = false)

    private fun managed(
        id: Int = 10,
        enabled: Boolean = true,
        quiet: Boolean = false,
    ) = ProfileUser(id, managed = true, enabled = enabled, quietMode = quiet, initialized = true)

    @Test
    fun aManagedEnabledNonQuietProfileIsAccepted() {
        assertNull(ProfileActivation.profileRefusal(managed(), parentUserId = 0))
    }

    @Test
    fun disabledQuietAndNonManagedUsersAreRefused() {
        assertEquals(
            ActivationRefusal.DISABLED,
            ProfileActivation.profileRefusal(managed(enabled = false), parentUserId = 0),
        )
        assertEquals(
            ActivationRefusal.QUIET,
            ProfileActivation.profileRefusal(managed(quiet = true), parentUserId = 0),
        )
        assertEquals(
            ActivationRefusal.NOT_MANAGED_PROFILE,
            ProfileActivation.profileRefusal(null, parentUserId = 0),
        )
        assertEquals(
            ActivationRefusal.NOT_MANAGED_PROFILE,
            ProfileActivation.profileRefusal(
                ProfileUser(11, managed = false, enabled = true, quietMode = false, initialized = true),
                parentUserId = 0,
            ),
        )
        assertEquals(
            ActivationRefusal.NOT_MANAGED_PROFILE,
            ProfileActivation.profileRefusal(managed(id = 0), parentUserId = 0),
        )
    }

    @Test
    fun ownerMustBeKnownAndAbsent() {
        assertNull(ProfileActivation.ownerRefusal(ProfileOwner(ownerKnown = true, owner = null)))
        assertEquals(
            ActivationRefusal.OWNER_UNKNOWN,
            ProfileActivation.ownerRefusal(ProfileOwner(ownerKnown = false, owner = null)),
        )
        assertEquals(
            ActivationRefusal.OWNER_PRESENT,
            ProfileActivation.ownerRefusal(
                ProfileOwner(ownerKnown = true, owner = "com.example.owner/.DeviceAdmin"),
            ),
        )
    }

    @Test
    fun theInstalledAppMustMatchVersionSignatureAndHaveNoSplits() {
        assertNull(ProfileActivation.appRefusal(app, sessionVersionCode = 109, sessionSignature = "abc123"))
        assertEquals(
            ActivationRefusal.APP_NOT_INSTALLED,
            ProfileActivation.appRefusal(null, sessionVersionCode = 109, sessionSignature = "abc123"),
        )
        assertEquals(
            ActivationRefusal.APP_VERSION_MISMATCH,
            ProfileActivation.appRefusal(
                app.copy(versionCode = 108),
                sessionVersionCode = 109,
                sessionSignature = "abc123",
            ),
        )
        assertEquals(
            ActivationRefusal.APP_SIGNATURE_UNREADABLE,
            ProfileActivation.appRefusal(
                app.copy(signerMd5 = null),
                sessionVersionCode = 109,
                sessionSignature = "abc123",
            ),
        )
        assertEquals(
            ActivationRefusal.APP_SIGNATURE_MISMATCH,
            ProfileActivation.appRefusal(
                app.copy(signerMd5 = "def456"),
                sessionVersionCode = 109,
                sessionSignature = "abc123",
            ),
        )
        assertEquals(
            ActivationRefusal.APP_SPLITS,
            ProfileActivation.appRefusal(
                app.copy(splits = true),
                sessionVersionCode = 109,
                sessionSignature = "abc123",
            ),
        )
    }

    @Test
    fun readinessRequiresARunningUnlockedInitializedUser() {
        assertNull(ProfileActivation.readinessRefusal(running = true, unlocked = true, initialized = true))
        assertNull(ProfileActivation.readinessRefusal(running = true, unlocked = true, initialized = null))
        assertEquals(
            ActivationRefusal.USER_NOT_RUNNING,
            ProfileActivation.readinessRefusal(running = false, unlocked = true, initialized = true),
        )
        assertEquals(
            ActivationRefusal.USER_NOT_UNLOCKED,
            ProfileActivation.readinessRefusal(running = true, unlocked = false, initialized = true),
        )
        assertEquals(
            ActivationRefusal.USER_NOT_INITIALIZED,
            ProfileActivation.readinessRefusal(running = true, unlocked = true, initialized = false),
        )
    }
}
