package app.tekit.adb

import app.tekit.protocol.Endpoints
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PrimaryStartupTest {
    private val component = "app.tekit/.SettingsActivity"
    private val userId = 10

    @Test
    fun acceptsDispatchOrADeferredAppSwitch() {
        for (result in listOf(0, 2, 3, 100)) {
            requirePrimaryLaunchAccepted(result, component, userId)
        }
    }

    @Test
    fun rejectsOtherActivityManagerResults() {
        for (result in listOf(-96, -1, 1, 4, 99, 101)) {
            val failure = assertThrows(BootstrapFailure::class.java) {
                requirePrimaryLaunchAccepted(result, component, userId)
            }
            assertEquals(
                "could not start $component as user $userId: Activity Manager result $result",
                failure.message,
            )
        }
    }

    @Test
    fun acceptsProfileUserAndVersionBoundaries() {
        for ((user, version) in listOf(1 to 1, Endpoints.MAX_USER_ID to Int.MAX_VALUE)) {
            val (token, requestUser, requestVersion) = PrimaryStartup(user, version).request.split(':')
            assertEquals(4, UUID.fromString(token).version())
            assertEquals(2, UUID.fromString(token).variant())
            assertEquals(user.toString(), requestUser)
            assertEquals(version.toString(), requestVersion)
        }
    }

    @Test
    fun rejectsInvalidProfileUserIdsAndVersions() {
        for (user in listOf(-1, Endpoints.USER_ID, Endpoints.MAX_USER_ID + 1)) {
            assertThrows(IllegalArgumentException::class.java) { PrimaryStartup(user, 1) }
        }
        for (version in listOf(-1, 0)) {
            assertThrows(IllegalArgumentException::class.java) { PrimaryStartup(userId, version) }
        }
    }

    @Test
    fun createsANewRequestForTheSameProfileAndVersion() {
        assertNotEquals(PrimaryStartup(userId, 110).request, PrimaryStartup(userId, 110).request)
    }

    @Test
    fun keepsTheInstallerExtraNameStable() {
        assertEquals("app.tekit.installer.APP_CONFIG", Endpoints.EXTRA_INSTALLER_APP_CONFIG)
    }
}
