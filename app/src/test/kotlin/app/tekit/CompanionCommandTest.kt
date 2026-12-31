package app.tekit

import app.tekit.client.DaemonCommand
import app.tekit.companion.CompanionCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CompanionCommandTest {
    private val sourceDir = "/data/app/~~abc==/app.tekit-xyz==/base.apk"

    @Test
    fun buildsOneCommandForBothStagesOfCompanionActivation() {
        val command = CompanionCommand.command(sourceDir)

        assertEquals(
            "/system/bin/app_process -cp $sourceDir /system/bin " +
                "--nice-name=tekit-daemon app.tekit.daemon.DaemonMain " +
                "--replace --jump-engineermode --open-companion",
            command,
        )
        assertEquals(DaemonCommand.companion(sourceDir), command)
        assertFalse(command.contains("/system/bin/sh"))
        assertFalse(command.contains("hydrate"))
        assertFalse(command.contains("companion-user"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsASourceDirectoryThatContainsWhitespace() {
        CompanionCommand.command("/data/app/a b/base.apk")
    }
}
