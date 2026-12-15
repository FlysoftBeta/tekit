package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellCommandsTest {
    private val component = "app.tekit/app.tekit.SettingsActivity"
    private val extraKey = Endpoints.EXTRA_INSTALLER_APP_CONFIG
    private val extraValue = "eyJ1c2VyQ29uZmlnIjp0cnVlfQ=="

    @Test
    fun startsTheAppWithoutAnExtra() {
        assertEquals(
            listOf("start", "-W", "-n", component),
            ShellCommands.startAppArgs(component),
        )
    }

    @Test
    fun appendsTheInstallerExtraAfterTheComponent() {
        assertEquals(
            listOf("start", "-W", "-n", component, "--es", extraKey, extraValue),
            ShellCommands.startAppArgs(component, extraKey to extraValue),
        )
    }

    @Test
    fun passesTheBase64ValueAsOneArgument() {
        val args = ShellCommands.startAppArgs(component, extraKey to extraValue)
        assertEquals(extraValue, args.last())
        assertEquals("--es", args[args.size - 3])
    }

    @Test
    fun keepsTheExtraNameStable() {
        assertEquals("app.tekit.installer.APP_CONFIG", Endpoints.EXTRA_INSTALLER_APP_CONFIG)
    }
}
