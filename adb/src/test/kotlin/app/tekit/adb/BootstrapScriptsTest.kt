package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapScriptsTest {
    private val pushedApk = "/data/local/tmp/tekit-install.apk"

    @Test
    fun profileSetupRunsThePushedHelperAsUid1000() {
        assertEquals(
            "/system/bin/env CLASSPATH=$pushedApk /system/bin/app_process /system/bin " +
                "app.tekit.daemon.ProfileSetupMain --result ${BootstrapChannel.PROFILE_RESULT}",
            profileSetupCommand(pushedApk),
        )
    }

    @Test
    fun profileSetupCommandHasNoPackagesFile() {
        val command = profileSetupCommand(pushedApk)
        assertFalse(command.contains("--packages"))
        assertFalse(command.contains("system-packages"))
    }

    @Test
    fun profileSetupRejectsAPathWithWhitespace() {
        assertThrows(IllegalArgumentException::class.java) {
            profileSetupCommand("/data/local/tmp/a b.apk")
        }
        assertThrows(IllegalArgumentException::class.java) {
            profileSetupCommand("  ")
        }
    }

    @Test
    fun profileScriptStartsTheHelperAndReportsStatusAndTimeout() {
        val script = profileScript(pushedApk)
        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue(script.contains("exec >${BootstrapChannel.PROFILE_LOG} 2>&1\n"))
        assertTrue(script.contains("echo started > ${BootstrapChannel.PROFILE_STARTED}\n"))
        assertTrue(script.contains("${profileSetupCommand(pushedApk)} &"))
        assertTrue(script.contains("remaining=$PROFILE_SETUP_WAIT_SECONDS"))
        assertTrue(script.contains("${BootstrapChannel.PROFILE_RESULT}"))
        assertTrue(script.contains("\"rc=\$rc timeout=no\" > ${BootstrapChannel.PROFILE_STATUS}"))
        assertTrue(script.contains("\"rc=124 timeout=yes\" > ${BootstrapChannel.PROFILE_STATUS}"))
        assertTrue(script.contains("kill \"\$pid\""))
    }

    @Test
    fun theProfileWaitCoversTheHelperTimeout() {
        assertTrue(PROFILE_SETUP_WAIT_SECONDS >= 120)
        assertTrue(PROFILE_RESULT_TIMEOUT_MS > PROFILE_SETUP_WAIT_SECONDS * 1000L)
        assertTrue(profileScript(pushedApk).contains("sleep 1"))
    }

    @Test
    fun parsesTheProfileStatus() {
        assertEquals(
            ProfileScriptStatus(rc = 0, timeout = false),
            parseProfileScriptStatus("rc=0 timeout=no\n"),
        )
        assertEquals(
            ProfileScriptStatus(rc = 124, timeout = true),
            parseProfileScriptStatus("rc=124 timeout=yes"),
        )
        assertNull(parseProfileScriptStatus("rc=0"))
        assertNull(parseProfileScriptStatus("timeout=no"))
    }

    @Test
    fun parsesOnlyAValidManagedUserIdFromTheProfileResult() {
        assertEquals(10, parseProfileUserId("userId=10\n"))
        assertEquals(99_999, parseProfileUserId("prefix userId=99999 suffix"))
        assertNull(parseProfileUserId("userId=0"))
        assertNull(parseProfileUserId("userId=100000"))
        assertNull(parseProfileUserId("userId=-1"))
        assertNull(parseProfileUserId("error=createProfile returned null"))
        assertNull(parseProfileUserId("userId="))
    }

    @Test
    fun acceptsTheMainUserAndProfileUserIds() {
        assertEquals(0, requireValidUserId(0))
        assertEquals(Endpoints.MAX_USER_ID, requireValidUserId(Endpoints.MAX_USER_ID))
        assertThrows(IllegalArgumentException::class.java) { requireValidUserId(-1) }
        assertThrows(IllegalArgumentException::class.java) {
            requireValidUserId(Endpoints.MAX_USER_ID + 1)
        }
    }

    @Test
    fun parsesThePidsPrintedByPidof() {
        assertEquals(listOf(123, 456), parsePids("123 456\n"))
        assertEquals(emptyList<Int>(), parsePids(" \n"))
        assertFalse(parsePids("not-a-pid").isNotEmpty())
    }
}
