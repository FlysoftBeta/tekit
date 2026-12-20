package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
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
    fun rejectsInvalidProfileUserIdsAndVersions() {
        for (user in listOf(-1, Endpoints.USER_ID, Endpoints.MAX_USER_ID + 1)) {
            assertThrows(IllegalArgumentException::class.java) { PrimaryStartup(user, 1).open() }
        }
        for (version in listOf(-1, 0)) {
            assertThrows(IllegalArgumentException::class.java) { PrimaryStartup(userId, version).open() }
        }
    }

    @Test
    fun keepsTheInstallerExtraNameStable() {
        assertEquals("app.tekit.installer.APP_CONFIG", Endpoints.EXTRA_INSTALLER_APP_CONFIG)
    }
}
