package app.tekit

import app.tekit.companion.CompanionCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionCommandTest {
    private val directory = "/storage/emulated/10/Android/data/app.tekit/files"

    @Test
    fun stageOneAsksCompanionForStageTwoThenOpensMainUsersEngineeringMode() {
        val script = CompanionCommand.stageOne(10, "$directory/stage2.ready", "token123")

        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue(
            script.contains(
                "am broadcast --include-stopped-packages --user 10 " +
                    "-n app.tekit/.companion.CompanionStageReceiver " +
                    "-a app.tekit.companion.STAGE2 " +
                    "--es app.tekit.companion.STAGE2_TOKEN token123",
            ),
        )
        assertTrue(script.contains("cat '$directory/stage2.ready' 2>/dev/null"))
        assertTrue(script.contains("= \"token123\""))
        assertTrue(script.indexOf("am broadcast") < script.indexOf("am start"))
        assertTrue(
            script.contains(
                "am start --user 0 -n com.sprd.engineermode/com.sprd.engineermode.EngineerModeActivity",
            ),
        )
        assertFalse(script.contains("DaemonMain"))
    }

    @Test
    fun stageTwoStartsTheDaemonFromMainUsersEngineeringModeForTheCompanionUser() {
        val script = CompanionCommand.stageTwo("/data/app/app.tekit/base.apk", 10)

        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue(script.contains("CLASSPATH='/data/app/app.tekit/base.apk'"))
        assertTrue(script.contains("DaemonMain hydrate --companion-user 10 --replace"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun stageOneRejectsATokenThatIsNotAWord() {
        CompanionCommand.stageOne(10, "$directory/stage2.ready", "two words")
    }

    @Test
    fun commandPassesTheScriptPathToTheShell() {
        assertEquals(
            "/system/bin/sh $directory/companion.sh",
            CompanionCommand.command("$directory/companion.sh"),
        )
    }
}
