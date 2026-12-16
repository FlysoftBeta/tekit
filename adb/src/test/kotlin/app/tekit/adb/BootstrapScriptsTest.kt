package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapScriptsTest {
    private val sourceDir = "/data/app/~~abc==/app.tekit-xyz==/base.apk"
    private val metadata = ApkMetadata(
        packageName = Endpoints.APP_PACKAGE,
        versionCode = 55,
        versionName = "2.0.0",
        signature = "0123456789abcdef0123456789abcdef",
        md5 = "fedcba9876543210fedcba9876543210",
        size = 12_345_678L,
    )
    private val row = SelfRowCommand.fromApk(metadata)

    @Test
    fun rowScriptUpdatesTheRowThenWritesTheStatus() {
        val script = rowScript(row)
        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue(script.contains("exec >${BootstrapChannel.ROW_LOG} 2>&1\n"))
        assertTrue(script.contains("echo started > ${BootstrapChannel.ROW_STARTED}\n"))
        assertTrue(script.contains(SelfRowCommand.full(row) + "\n"))
        assertTrue(script.contains(SelfRowCommand.query()))
        assertTrue(script.contains(BootstrapChannel.ROW_STATUS))
        assertTrue(script.contains("present=yes"))
    }

    @Test
    fun profileSetupRunsTheInstalledHelperAsUid1000() {
        assertEquals(
            "/system/bin/env CLASSPATH=$sourceDir /system/bin/app_process /system/bin " +
                "app.tekit.daemon.ProfileSetupMain --packages " +
                "${BootstrapChannel.SYSTEM_PACKAGES} --result ${BootstrapChannel.PROFILE_RESULT}",
            profileSetupCommand(sourceDir),
        )
    }

    @Test
    fun profileSetupRejectsASourceDirectoryWithWhitespace() {
        assertThrows(IllegalArgumentException::class.java) {
            profileSetupCommand("/data/app/a b/base.apk")
        }
        assertThrows(IllegalArgumentException::class.java) {
            profileSetupCommand("  ")
        }
    }

    @Test
    fun profileScriptStartsTheHelperAndReportsStatusAndTimeout() {
        val script = profileScript(sourceDir)
        assertTrue(script.startsWith("#!/system/bin/sh\n"))
        assertTrue(script.contains("exec >${BootstrapChannel.PROFILE_LOG} 2>&1\n"))
        assertTrue(script.contains("echo started > ${BootstrapChannel.PROFILE_STARTED}\n"))
        assertTrue(script.contains("${profileSetupCommand(sourceDir)} &"))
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
        assertTrue(profileScript(sourceDir).contains("sleep 1"))
    }

    @Test
    fun parsesTheRowStatus() {
        assertEquals(
            RowScriptStatus(rc = 0, present = true),
            parseRowScriptStatus("rc=0 present=yes\n"),
        )
        assertEquals(
            RowScriptStatus(rc = 2, present = false),
            parseRowScriptStatus("rc=2 present=no"),
        )
        assertNull(parseRowScriptStatus("rc=0"))
        assertNull(parseRowScriptStatus("present=yes"))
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
    fun keepsOnlySortedDistinctSystemPackages() {
        val packages = listOf(
            InstalledPackage("com.example.user", 0),
            InstalledPackage("com.example.zeta", SYSTEM_APPLICATION_FLAG),
            InstalledPackage("com.example.alpha", SYSTEM_APPLICATION_FLAG),
            InstalledPackage("com.example.updated", SYSTEM_APPLICATION_FLAG or 0x80),
            InstalledPackage("com.example.zeta", SYSTEM_APPLICATION_FLAG),
            InstalledPackage(" ", SYSTEM_APPLICATION_FLAG),
            InstalledPackage("com.example.blank", 0),
        )
        assertEquals(
            listOf("com.example.alpha", "com.example.updated", "com.example.zeta"),
            SystemPackages.names(packages),
        )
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
