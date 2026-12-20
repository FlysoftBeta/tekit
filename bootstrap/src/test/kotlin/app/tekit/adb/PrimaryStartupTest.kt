package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PrimaryStartupTest {
    private val component = "app.tekit/.sharing.testfixture.StatusSharingPrimaryLauncherActivity"
    private val userId = 10
    private val result = ShellResult(
        argv = listOf(ShellCommands.AM) + ShellCommands.startAppArgs(component, userId = userId),
        stdout = """
            Starting: Intent { flg=0x24000000 cmp=$component (has extras) }
            Status: timeout
            Activity: $component
            WaitTime: 13598
            Complete
        """.trimIndent(),
        stderr = "",
        exitCode = 0,
        timedOut = false,
    )

    @Test
    fun acceptsAndroidDisplayTimeout() {
        requirePrimaryLaunchAccepted(result, component, userId)
    }

    @Test
    fun acceptsNormalActivityStart() {
        val stdout = """
            Starting: Intent { flg=0x24000000 cmp=$component (has extras) }
            Status: ok
            Activity: $component
            TotalTime: 450
            WaitTime: 462
            Complete
        """.trimIndent()
        requirePrimaryLaunchAccepted(result.copy(stdout = stdout), component, userId)
    }

    @Test
    fun rejectsShellProcessTimeout() {
        val failure = assertThrows(BootstrapFailure::class.java) {
            requirePrimaryLaunchAccepted(result.copy(stdout = "", exitCode = 137, timedOut = true), component, userId)
        }
        assertEquals("could not start $component as user $userId: am start timed out", failure.message)
    }

    @Test
    fun rejectsNonzeroExit() {
        val failure = assertThrows(BootstrapFailure::class.java) {
            requirePrimaryLaunchAccepted(result.copy(stdout = "", exitCode = 1), component, userId)
        }
        assertEquals("could not start $component as user $userId: am start exited with code 1", failure.message)
    }

    @Test
    fun rejectsAndroidErrorEvenWhenTheProcessExitsNormally() {
        val failure = assertThrows(BootstrapFailure::class.java) {
            requirePrimaryLaunchAccepted(
                result.copy(stdout = "", stderr = "Error: Activity class $component does not exist"),
                component,
                userId,
            )
        }
        assertEquals("could not start $component as user $userId: Android refused the activity start", failure.message)
    }
}
