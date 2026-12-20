package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ShellCommandsTest {
    private val component = "app.tekit/app.tekit.SettingsActivity"
    private val extraKey = Endpoints.EXTRA_INSTALLER_APP_CONFIG
    private val extraValue = "eyJ1c2VyQ29uZmlnIjp0cnVlfQ=="
    private val start = listOf("start", "-W", "--activity-clear-top", "--activity-single-top", "-n", component)

    @Test
    fun startsTheAppWithoutAnExtra() {
        assertEquals(
            start,
            ShellCommands.startAppArgs(component),
        )
    }

    @Test
    fun appendsTheInstallerExtraAfterTheComponent() {
        assertEquals(
            start + listOf("--es", extraKey, extraValue),
            ShellCommands.startAppArgs(component, listOf(extraKey to extraValue)),
        )
    }

    @Test
    fun passesTheBase64ValueAsOneArgument() {
        val args = ShellCommands.startAppArgs(component, listOf(extraKey to extraValue))
        assertEquals(extraValue, args.last())
        assertEquals("--es", args[args.size - 3])
    }

    @Test
    fun keepsTheExtraNameStable() {
        assertEquals("app.tekit.installer.APP_CONFIG", Endpoints.EXTRA_INSTALLER_APP_CONFIG)
    }

    @Test
    fun startsTheAppForATargetUserBeforeTheInstallerExtra() {
        val request = "4e910e7a-b88e-46ba-abe6-ac40ac362567:10:110"
        assertEquals(
            start + listOf(
                "--user",
                "10",
                "--es",
                Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST,
                request,
                "--es",
                extraKey,
                extraValue,
            ),
            ShellCommands.startAppArgs(
                component,
                listOf(Endpoints.EXTRA_PRIMARY_STARTUP_REQUEST to request, extraKey to extraValue),
                10,
            ),
        )
    }

    @Test
    fun startsTheAppForATargetUserWithoutAnExtra() {
        assertEquals(
            start + listOf("--user", "10"),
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
