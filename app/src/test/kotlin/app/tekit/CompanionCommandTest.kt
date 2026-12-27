package app.tekit

import app.tekit.companion.CompanionCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionCommandTest {
    @Test
    fun commandStartsDaemonInTheExistingHydrateModeForTheCompanionUser() {
        val script = CompanionCommand.script("/data/app/app.tekit/base.apk", 10)

        assertTrue(script.contains("CLASSPATH='/data/app/app.tekit/base.apk'"))
        assertTrue(script.contains("DaemonMain hydrate --companion-user 10 --replace"))
        assertEquals(
            "/system/bin/sh /storage/emulated/10/Android/data/app.tekit/files/companion.sh",
            CompanionCommand.command("/storage/emulated/10/Android/data/app.tekit/files/companion.sh"),
        )
    }
}
