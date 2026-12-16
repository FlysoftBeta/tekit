package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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

    @Test
    fun startsTheAppForATargetUserBeforeTheInstallerExtra() {
        assertEquals(
            listOf(
                "start",
                "-W",
                "-n",
                component,
                "--user",
                "10",
                "--es",
                extraKey,
                extraValue,
            ),
            ShellCommands.startAppArgs(component, extraKey to extraValue, 10),
        )
    }

    @Test
    fun startsTheAppForATargetUserWithoutAnExtra() {
        assertEquals(
            listOf("start", "-W", "-n", component, "--user", "10"),
            ShellCommands.startAppArgs(component, userId = 10),
        )
    }

    @Test
    fun rejectsAnInvalidTargetUser() {
        assertThrows(IllegalArgumentException::class.java) {
            ShellCommands.startAppArgs(component, userId = 100_000)
        }
    }

    @Test
    fun buildsTheSystemShellInvocationAsOneArgument() {
        assertEquals(
            listOf("/system/bin/sh", "-c", "pidof tekit-daemon"),
            ShellCommands.shellArgs("pidof tekit-daemon"),
        )
    }

    @Test
    fun looksUpAProcessByExactName() {
        assertEquals(
            listOf("/system/bin/pidof", "tekit-daemon"),
            ShellCommands.pidofArgs(Endpoints.DAEMON_NICE_NAME),
        )
    }
}
