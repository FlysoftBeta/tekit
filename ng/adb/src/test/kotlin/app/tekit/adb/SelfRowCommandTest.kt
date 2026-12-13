package app.tekit.adb

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfRowCommandTest {
    private val metadata = ApkMetadata(
        packageName = Endpoints.APP_PACKAGE,
        versionCode = 55,
        versionName = "2.0.0-ng",
        signature = "0123456789abcdef0123456789abcdef",
        md5 = "fedcba9876543210fedcba9876543210",
        size = 12_345_678L,
    )

    private val row = SelfRowCommand.fromApk(metadata)

    @Test
    fun buildsTheRowFromTheApkMetadata() {
        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals("tekit", row.name)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals(
            "https://api.changyan.com/tekit/apk/fedcba9876543210fedcba9876543210.apk",
            row.downloadUrl,
        )
        assertEquals(0, row.type)
        assertEquals(metadata.size, row.size)
        assertEquals(metadata.versionCode, row.versionCode)
        assertEquals(metadata.versionName, row.versionName)
        assertEquals(metadata.signature, row.signature)
        assertEquals(metadata.md5, row.md5)
        assertEquals(5.0f, row.rating, 0.0f)
    }

    @Test
    fun queriesThePackageNameOnly() {
        assertEquals(
            "/system/bin/content query " +
                "--uri content://com.iflytek.mdmservice.provider.AppInfoProvider/policy " +
                "--projection PACKAGE_NAME --where \"PACKAGE_NAME='app.tekit'\"",
            SelfRowCommand.query(),
        )
    }

    @Test
    fun updatesTheRowSelectedByPackageName() {
        assertEquals(
            "/system/bin/content update " +
                "--uri content://com.iflytek.mdmservice.provider.AppInfoProvider/policy " +
                "--bind appId:l:1922656 --bind name:s:tekit --bind packageName:s:app.tekit " +
                "--bind downloadUrl:s:https://api.changyan.com/tekit/apk/" +
                "fedcba9876543210fedcba9876543210.apk --bind type:i:0 --bind size:l:12345678 " +
                "--bind versionCode:i:55 --bind versionName:s:2.0.0-ng " +
                "--bind appSignature:s:0123456789abcdef0123456789abcdef " +
                "--bind md5:s:fedcba9876543210fedcba9876543210 --bind rating:f:5.0 " +
                "--where \"PACKAGE_NAME='app.tekit'\"",
            SelfRowCommand.update(row),
        )
    }

    @Test
    fun insertsTheSameBindsWithoutAWhereClause() {
        val insert = SelfRowCommand.insert(row)
        assertTrue(insert.startsWith("/system/bin/content insert --uri content://"))
        assertFalse(insert.contains("--where"))
        assertEquals(
            SelfRowCommand.update(row)
                .substringBefore(" --where")
                .replaceFirst(" update ", " insert "),
            insert,
        )
    }

    @Test
    fun selectsUpdateOrInsertInOneFixedIfCommand() {
        val command = SelfRowCommand.full(row)
        assertEquals(
            "if ${SelfRowCommand.query()} | grep -q app.tekit; then " +
                "${SelfRowCommand.update(row)}; else ${SelfRowCommand.insert(row)}; fi",
            command,
        )
        assertTrue(command.startsWith("if /system/bin/content query "))
        assertTrue(command.contains(" | grep -q app.tekit; then /system/bin/content update "))
        assertTrue(command.contains("; else /system/bin/content insert "))
        assertTrue(command.endsWith("; fi"))
        assertFalse(command.contains("\n"))
        // The query and the update each select the row; the insert must not.
        assertEquals(2, Regex("--where").findAll(command).count())
        assertEquals(22, Regex("--bind").findAll(command).count())
    }

    @Test
    fun writesEveryBindExactlyOnce() {
        val binds = binds(SelfRowCommand.update(row))
        assertEquals(
            listOf(
                "appId",
                "name",
                "packageName",
                "downloadUrl",
                "type",
                "size",
                "versionCode",
                "versionName",
                "appSignature",
                "md5",
                "rating",
            ),
            binds.map { it.substringBefore(':') },
        )
        assertEquals(binds.size, binds.toSet().size)
    }

    @Test
    fun quotesAVersionNameThatContainsSpaces() {
        val spaced = row.copy(versionName = "2.0 beta")
        val insert = SelfRowCommand.insert(spaced)
        assertTrue(insert.contains("--bind \"versionName:s:2.0 beta\""))
        assertFalse(insert.contains("--bind versionName:s:2.0 beta "))
    }

    @Test
    fun quotesShellMetacharactersInTheVersionName() {
        val expanded = row.copy(versionName = "a;b\$c")
        val insert = SelfRowCommand.insert(expanded)
        assertTrue(insert.contains("--bind \"versionName:s:a;b\\\$c\""))
    }

    /** Extracts the argument after each `--bind`, including a quoted one. */
    private fun binds(command: String): List<String> =
        BIND.findAll(command)
            .map { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }
            .toList()

    private companion object {
        val BIND = Regex("--bind (?:\"([^\"]*)\"|(\\S+))")
    }
}
